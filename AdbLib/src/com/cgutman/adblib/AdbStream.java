package com.cgutman.adblib;

import java.io.Closeable;
import java.io.IOException;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * This class abstracts the underlying ADB streams
 * @author Cameron Gutman
 */
public class AdbStream implements Closeable {
	
	/** The AdbConnection object that the stream communicates over */
	private AdbConnection adbConn;
	
	/** The local ID of the stream */
	private int localId;
	
	/** The remote ID of the stream */
	private int remoteId;
	
	/** Indicates whether a write is currently allowed */
	private AtomicBoolean writeReady;
	
	/** A queue of data from the target's write packets */
	private Queue<byte[]> readQueue;
	
	/** Indicates whether the connection is closed already */
	private boolean isClosed;
	
	/**
	 * Creates a new AdbStream object on the specified AdbConnection
	 * with the given local ID.
	 * @param adbConn AdbConnection that this stream is running on
	 * @param localId Local ID of the stream
	 */
	public AdbStream(AdbConnection adbConn, int localId)
	{
		this.adbConn = adbConn;
		this.localId = localId;
		this.readQueue = new ConcurrentLinkedQueue<byte[]>();
		this.writeReady = new AtomicBoolean(false);
		this.isClosed = false;
	}
	
	/**
	 * Called by the connection thread to indicate newly received data.
	 * @param payload Data inside the write message
	 */
	void addPayload(byte[] payload)
	{
		synchronized (readQueue) {
			readQueue.add(payload);
			readQueue.notifyAll();
		}
	}
	
	/**
	 * Called by the connection thread to send an OKAY packet, allowing the
	 * other side to continue transmission.
	 * @throws IOException If the connection fails while sending the packet
	 */
	void sendReady() throws IOException
	{
		/* Generate and send a READY packet */
		byte[] packet = AdbProtocol.generateReady(localId, remoteId);
		adbConn.outputStream.write(packet);
		adbConn.outputStream.flush();
	}
	
	/**
	 * Called by the connection thread to update the remote ID for this stream
	 * @param remoteId New remote ID
	 */
	void updateRemoteId(int remoteId)
	{
		this.remoteId = remoteId;
	}
	
	/**
	 * Called by the connection thread to indicate the stream is okay to send data.
	 */
	void readyForWrite()
	{
		writeReady.set(true);
	}
	
	/**
	 * Called by the connection thread to notify that the stream was closed by the peer.
	 */
	void notifyClose()
	{
		/* We don't call close() because it sends another CLOSE */
		isClosed = true;
		
		/* Unwait readers and writers */
		synchronized (this) {
			notifyAll();
		}
		synchronized (readQueue) {
			readQueue.notifyAll();
		}
	}
	
	/**
	 * Reads a pending write payload from the other side.
	 * 兼容旧调用：阻塞等待直到有数据或流关闭（无限等待）。
	 * @return Byte array containing the payload of the write
	 * @throws InterruptedException If we are unable to wait for data
	 * @throws IOException If the stream fails while waiting
	 */
	public byte[] read() throws InterruptedException, IOException
	{
		return read(0);
	}

	/**
	 * Reads a pending write payload from the other side, waiting at most timeoutMs.
	 * @param timeoutMs 最大等待毫秒数；0 或负数表示无限等待（与原无参 read() 语义一致）
	 * @return Byte array containing the payload of the write
	 * @throws InterruptedException If we are unable to wait for data
	 * @throws IOException 如果流已关闭，或等待超时（异常消息为 "read timeout"）
	 */
	public byte[] read(long timeoutMs) throws InterruptedException, IOException
	{
		byte[] data = null;
		long deadline = (timeoutMs > 0) ? (System.currentTimeMillis() + timeoutMs) : 0;

		synchronized (readQueue) {
			/* Wait for the connection to close or data to be received */
			while (!isClosed && (data = readQueue.poll()) == null) {
				if (deadline > 0) {
					long remaining = deadline - System.currentTimeMillis();
					if (remaining <= 0) {
						throw new IOException("read timeout");
					}
					readQueue.wait(remaining);
				} else {
					readQueue.wait();
				}
			}

			if (isClosed) {
				throw new IOException("Stream closed");
			}
		}

		return data;
	}
	
	/**
	 * Sends a write packet with a given String payload.
	 * @param payload Payload in the form of a String
	 * @throws IOException If the stream fails while sending data
	 * @throws InterruptedException If we are unable to wait to send data
	 */
	public void write(String payload) throws IOException, InterruptedException
	{
		/* ADB needs null-terminated strings */
		write(payload.getBytes("UTF-8"), false);
		write(new byte[]{0}, true);
	}
	
	/**
	 * Sends a write packet with a given byte array payload.
	 * @param payload Payload in the form of a byte array
	 * @throws IOException If the stream fails while sending data
	 * @throws InterruptedException If we are unable to wait to send data
	 */
	public void write(byte[] payload) throws IOException, InterruptedException
	{
		write(payload, true);
	}
	
	/** 写操作等待 READY 的默认超时（毫秒），避免发送线程永久挂起 */
	private static final long WRITE_TIMEOUT_MS = 5000;

	/**
	 * Queues a write packet and optionally sends it immediately.
	 * @param payload Payload in the form of a byte array
	 * @param flush Specifies whether to send the packet immediately
	 * @throws IOException If the stream fails while sending data, or waiting for write readiness times out ("write timeout")
	 * @throws InterruptedException If we are unable to wait to send data
	 */
	public void write(byte[] payload, boolean flush) throws IOException, InterruptedException
	{
		long deadline = System.currentTimeMillis() + WRITE_TIMEOUT_MS;
		synchronized (this) {
			/* Make sure we're ready for a write（带超时等待，避免永久挂起） */
			while (!isClosed && !writeReady.compareAndSet(true, false)) {
				long remaining = deadline - System.currentTimeMillis();
				if (remaining <= 0) {
					throw new IOException("write timeout");
				}
				wait(remaining);
			}

			if (isClosed) {
				throw new IOException("Stream closed");
			}
		}
		
		/* Generate a WRITE packet and send it */
		byte[] packet = AdbProtocol.generateWrite(localId, remoteId, payload);
		adbConn.outputStream.write(packet);
		
		if (flush)
			adbConn.outputStream.flush();
	}

	/**
	 * Closes the stream. This sends a close message to the peer.
	 * @throws IOException If the stream fails while sending the close message.
	 */
	@Override
	public void close() throws IOException {
		synchronized (this) {
			/* This may already be closed by the remote host */
			if (isClosed)
				return;
			
			/* Notify readers/writers that we've closed */
			notifyClose();
		}
		
		byte[] packet = AdbProtocol.generateClose(localId, remoteId);
		adbConn.outputStream.write(packet);
		adbConn.outputStream.flush();
	}

	/**
	 * Retreives whether the stream is closed or not
	 * @return True if the stream is close, false if not
	 */
	public boolean isClosed() {
		return isClosed;
	}
}
