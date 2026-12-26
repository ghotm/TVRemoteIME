package com.cgutman.adblib;


import java.io.Closeable;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.UnsupportedEncodingException;
import java.net.ConnectException;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * This class represents an ADB connection.
 * @author Cameron Gutman
 */
public class AdbConnection implements Closeable {
	public interface ConnectionOnClosedListener{
		void onClosed();
	}

	/** The underlying socket that this class uses to
	 * communicate with the target device.
	 */
	private Socket socket;

	/** The last allocated local stream ID. The ID
	 * chosen for the next stream will be this value + 1.
	 * 使用 AtomicInteger 保证并发 open() 时自增原子性。
	 */
	private AtomicInteger lastLocalId;

	/**
	 * The input stream that this class uses to read from
	 * the socket.
	 */
	private InputStream inputStream;

	/**
	 * The output stream that this class uses to read from
	 * the socket.
	 */
	OutputStream outputStream;

	/**
	 * The backend thread that handles responding to ADB packets.
	 */
	private Thread connectionThread;

	/**
	 * Specifies whether a connect has been attempted
	 */
	private boolean connectAttempted;

	/**
	 * Specifies whether a CNXN packet has been received from the peer.
	 */
	private boolean connected;

	/**
	 * Specifies the maximum amount data that can be sent to the remote peer.
	 * This is only valid after connect() returns successfully.
	 */
	private int maxData;

	/**
	 * An initialized ADB crypto object that contains a key pair.
	 */
	private AdbCrypto crypto;

	/**
	 * Specifies whether this connection has already sent a signed token.
	 */
	private boolean sentSignature;

	/**
	 * A hash map of our open streams indexed by local ID.
	 * 使用 ConcurrentHashMap 保证连接线程与调用线程并发读写安全。
	 **/
	private Map<Integer, AdbStream> openStreams;

	private ConnectionOnClosedListener onClosedListener;
	public void setOnClosedListener(ConnectionOnClosedListener listener){
		this.onClosedListener = listener;
	}

	/**
	 * Internal constructor to initialize some internal state
	 */
	private AdbConnection()
	{
		openStreams = new ConcurrentHashMap<Integer, AdbStream>();
		lastLocalId = new AtomicInteger(0);
		connectionThread = createConnectionThread();
	}

	/**
	 * Creates a AdbConnection object associated with the socket and
	 * crypto object specified.
	 * @param socket The socket that the connection will use for communcation.
	 * @param crypto The crypto object that stores the key pair for authentication.
	 * @return A new AdbConnection object.
	 * @throws IOException If there is a socket error
	 */
	public static AdbConnection create(Socket socket, AdbCrypto crypto) throws IOException
	{
		AdbConnection newConn = new AdbConnection();

		newConn.crypto = crypto;

		newConn.socket = socket;
		newConn.inputStream = socket.getInputStream();
		newConn.outputStream = socket.getOutputStream();

		/* Disable Nagle because we're sending tiny packets */
		socket.setTcpNoDelay(true);

		return newConn;
	}

	/**
	 * Creates a new connection thread.
	 * @return A new connection thread.
	 */
	private Thread createConnectionThread()
	{
		@SuppressWarnings("resource")
		final AdbConnection conn = this;
		return new Thread(new Runnable() {
			@Override
			public void run() {
				while (!connectionThread.isInterrupted())
				{
					try {
						/* Read and parse a message off the socket's input stream */
						AdbProtocol.AdbMessage msg = AdbProtocol.AdbMessage.parseAdbMessage(inputStream);

						/* Verify magic and checksum */
						if (!AdbProtocol.validateMessage(msg))
							continue;

						switch (msg.command) {
						/* Stream-oriented commands */
							case AdbProtocol.CMD_OKAY:
							case AdbProtocol.CMD_WRTE:
							case AdbProtocol.CMD_CLSE:
							/* We must ignore all packets when not connected */
								if (!conn.connected)
									continue;

							/* Get the stream object corresponding to the packet */
								AdbStream waitingStream = openStreams.get(msg.arg1);
								if (waitingStream == null)
									continue;

								synchronized (waitingStream) {
									if (msg.command == AdbProtocol.CMD_OKAY) {
									/* We're ready for writes */
										waitingStream.updateRemoteId(msg.arg0);
										waitingStream.readyForWrite();

									/* Unwait an open/write */
										waitingStream.notify();
									} else if (msg.command == AdbProtocol.CMD_WRTE) {
									/* Got some data from our partner */
										waitingStream.addPayload(msg.payload);

									/* Tell it we're ready for more */
										waitingStream.sendReady();
									} else if (msg.command == AdbProtocol.CMD_CLSE) {
									/* He doesn't like us anymore :-( */
										conn.openStreams.remove(msg.arg1);

									/* Notify readers and writers */
										waitingStream.notifyClose();
									}
								}

								break;

							case AdbProtocol.CMD_AUTH:

								byte[] packet;

								if (msg.arg0 == AdbProtocol.AUTH_TYPE_TOKEN) {
								/* This is an authentication challenge */
									if (conn.sentSignature) {
									/* We've already tried our signature, so send our public key */
										packet = AdbProtocol.generateAuth(AdbProtocol.AUTH_TYPE_RSA_PUBLIC,
												conn.crypto.getAdbPublicKeyPayload());
									} else {
									/* We'll sign the token */
										packet = AdbProtocol.generateAuth(AdbProtocol.AUTH_TYPE_SIGNATURE,
												conn.crypto.signAdbTokenPayload(msg.payload));
										conn.sentSignature = true;
									}

								/* Write the AUTH reply */
									conn.outputStream.write(packet);
									conn.outputStream.flush();
								}
								break;

							case AdbProtocol.CMD_CNXN:
								synchronized (conn) {
								/* We need to store the max data size */
									conn.maxData = msg.arg1;

								/* Mark us as connected and unwait anyone waiting on the connection */
									conn.connected = true;
									conn.notifyAll();
								}
								break;

							default:
							/* Unrecognized packet, just drop it */
								break;
						}
					}catch (SocketTimeoutException e){
						// 等待 CNXN（可能正在等用户在设备上点授权弹窗）期间的读超时不是断开，
						// 继续等待而不是退出连接线程，否则会把授权等待半途掐断。
						if(conn.connectAttempted && !conn.connected){
							continue;
						}
					} catch (Exception e) {
						/* The cleanup is taken care of by a combination of this thread
						 * and close() */
						e.printStackTrace();
						break;
					}
				}

				/* This thread takes care of cleaning up pending streams */
				synchronized (conn) {
					cleanupStreams();
					conn.notifyAll();
					conn.connectAttempted = false;

					ConnectionOnClosedListener listener = conn.onClosedListener;
					if(listener != null)listener.onClosed();
				}
			}
		});
	}

	/** open() 等流 OKAY 响应的超时（毫秒） */
	private static final long OPEN_TIMEOUT_MS = 10000;
	/**
	 * 等待对端 CNXN（含首次 ADB 密钥授权弹窗等待用户点击「允许」）的超时（毫秒）。
	 * adbd 在收到新客户端连接时可能弹出 UsbDebuggingActivity 等待用户操作，
	 * 原 5 秒超时会在用户来不及授权前就丢弃连接，导致每次按键反复弹授权框。
	 * 按用户要求放宽到 10 分钟，给用户充足时间完成授权。
	 */
	private static final long CONNECT_TIMEOUT_MS = 10 * 60 * 1000;

	/**
	 * Gets the max data size that the remote client supports.
	 * A connection must have been attempted before calling this routine.
	 * This routine will block if a connection is in progress.
	 * @return The maximum data size indicated in the connect packet.
	 * @throws InterruptedException If a connection cannot be waited on.
	 * @throws IOException if the connection fails or waiting times out ("connect timeout")
	 */
	public int getMaxData() throws InterruptedException, IOException
	{
		if (!connectAttempted)
			throw new IllegalStateException("connect() must be called first");

		synchronized (this) {
			/* Block if a connection is pending, but not yet complete */
			long deadline = System.currentTimeMillis() + CONNECT_TIMEOUT_MS;
			while (!connected) {
				long remaining = deadline - System.currentTimeMillis();
				if (remaining <= 0) {
					throw new IOException("connect timeout");
				}
				wait(remaining);
			}

			if (!connected) {
				throw new IOException("Connection failed");
			}
		}

		return maxData;
	}

	/**
	 * Connects to the remote device. This routine will block until the connection
	 * completes.
	 * @throws IOException If the socket fails while connecting
	 * @throws InterruptedException If we are unable to wait for the connection to finish
	 */
	public void connect() throws IOException, InterruptedException
	{
		if (connected)
			throw new IllegalStateException("Already connected");

		/* Write the CONNECT packet */
		outputStream.write(AdbProtocol.generateConnect());
		outputStream.flush();

		/* Start the connection thread to respond to the peer */
		connectAttempted = true;
		connectionThread.start();

		/* Wait for the connection to go live */
		synchronized (this) {
			long deadline = System.currentTimeMillis() + CONNECT_TIMEOUT_MS;
			while (!connected) {
				long remaining = deadline - System.currentTimeMillis();
				if (remaining <= 0) {
					throw new IOException("connect timeout");
				}
				wait(remaining);
			}

			if (!connected) {
				throw new IOException("Connection failed");
			}
		}
	}



	/**
	 * Opens an AdbStream object corresponding to the specified destination.
	 * This routine will block until the connection completes.
	 * @param destination The destination to open on the target
	 * @return AdbStream object corresponding to the specified destination
	 * @throws UnsupportedEncodingException If the destination cannot be encoded to UTF-8
	 * @throws IOException If the stream fails while sending the packet
	 * @throws InterruptedException If we are unable to wait for the connection to finish
	 */
	public AdbStream open(String destination) throws UnsupportedEncodingException, IOException, InterruptedException
	{
		int localId = lastLocalId.incrementAndGet();

		if (!connectAttempted)
			throw new IllegalStateException("connect() must be called first");

		/* Wait for the connect response（带超时） */
		synchronized (this) {
			long deadline = System.currentTimeMillis() + OPEN_TIMEOUT_MS;
			while (!connected) {
				long remaining = deadline - System.currentTimeMillis();
				if (remaining <= 0) {
					throw new IOException("open timeout");
				}
				wait(remaining);
			}

			if (!connected) {
				throw new IOException("Connection failed");
			}
		}

		/* Add this stream to this list of half-open streams */
		AdbStream stream = new AdbStream(this, localId);
		openStreams.put(localId, stream);

		/* Send the open */
		try {
			outputStream.write(AdbProtocol.generateOpen(localId, destination));
			outputStream.flush();
		} catch (IOException e) {
			openStreams.remove(localId);
			throw e;
		}

		/* Wait for the connection thread to receive the OKAY（带超时） */
		synchronized (stream) {
			long deadline = System.currentTimeMillis() + OPEN_TIMEOUT_MS;
			long remaining = deadline - System.currentTimeMillis();
			if (remaining <= 0) {
				openStreams.remove(localId);
				throw new IOException("open timeout");
			}
			stream.wait(remaining);
		}

		/* Check if the open was rejected */
		if (stream.isClosed()) {
			openStreams.remove(localId);
			throw new ConnectException("Stream open actively rejected by remote peer");
		}

		/* We're fully setup now */
		return stream;
	}

	/**
	 * This function terminates all I/O on streams associated with this ADB connection
	 */
	private void cleanupStreams() {
		/* Close all streams on this connection（ConcurrentHashMap 允许弱一致迭代） */
		for (Map.Entry<Integer, AdbStream> entry : openStreams.entrySet()) {
			/* We handle exceptions for each close() call to avoid
			 * terminating cleanup for one failed close(). */
			try {
				entry.getValue().close();
			} catch (IOException e) {}
		}
		
		/* No open streams anymore */
		openStreams.clear();
	}

	/** This routine closes the Adb connection and underlying socket
	 * @throws IOException if the socket fails to close
	 */
	@Override
	public void close() throws IOException {
		/* If the connection thread hasn't spawned yet, there's nothing to do */
		if (connectionThread == null)
			return;

		connected = false;
		/* Closing the socket will kick the connection thread */
		socket.close();

		/* Wait for the connection thread to die */
		connectionThread.interrupt();
		try {
			connectionThread.join();
		} catch (InterruptedException e) { }
	}
}
