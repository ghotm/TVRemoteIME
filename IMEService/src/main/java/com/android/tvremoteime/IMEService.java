package com.android.tvremoteime;

import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.inputmethodservice.InputMethodService;
import android.os.Handler;
import android.os.IBinder;
import android.os.SystemClock;
import android.util.Log;
import android.view.KeyCharacterMap;
import android.view.KeyEvent;
import android.view.View;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputConnection;
import android.widget.Button;
import android.widget.ImageButton;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.view.ViewGroup;

import com.android.tvremoteime.server.RemoteServer;
import com.android.tvremoteime.server.RemoteServerFileManager;
import com.android.tvremoteime.adb.AdbUtil;
import com.android.tvremoteime.adb.HidKeyboard;

import java.io.IOException;


public class IMEService extends InputMethodService implements View.OnClickListener{
	public static String TAG = "TVRemoteIME";
	public static String ACTION = "com.android.tvremoteime";

	private boolean capsOn = false;
	private ImageButton btnCaps = null;
	private View focusedView = null;
	private ViewGroup mInputView = null;
	private boolean hideWindowByKey = false;

	private View helpDialog = null;
	private ImageView qrCodeImage = null;
	private TextView  addressView = null;

	private RemoteServer mServer = null;
	private LinearLayout qweLine = null;
	private LinearLayout asdLine = null;
	private LinearLayout zxcLine = null;

	private static final int SERVER_START_ERROR = 901;
	private static final int ERROR = 999;
	private static final int TOAST_MESSAGE = 1000;

	public static final int KEY_ACTION_PRESSED = 0;
	public static final int KEY_ACTION_DOWN = 1;
	public static final int KEY_ACTION_UP = 2;

	final Handler handler = new Handler();

	// BUG4 兜底：keydown 后若长时间未收到 keyup，自动补发 ACTION_UP，避免系统持续长按
	// 时长需大于前端 5 秒熔断，作为最终保险
	private static final long KEY_AUTO_UP_DELAY = 6000;
	private volatile int lastKeyDownCode = -1;
	private volatile long lastKeyDownTime = 0;
	// 记录最近一次 KEY_ACTION_DOWN 实际走的是哪条通道：true=ADB（shell:input keyevent 自带 down+up），
	// false=IME（sendKeyEvent 只发了 DOWN，需要配对 UP）。供 UP 阶段判断是否需要再发 IME 事件。
	private volatile boolean lastKeyDownSentViaAdb = false;
	private final Runnable keyAutoUpRunnable = new Runnable() {
		@Override
		public void run() {
			int kc = lastKeyDownCode;
			if (kc != -1 && !lastKeyDownSentViaAdb && SystemClock.uptimeMillis() - lastKeyDownTime >= KEY_AUTO_UP_DELAY) {
				InputConnection ic = getCurrentInputConnection();
				if (ic != null) {
					long t = SystemClock.uptimeMillis();
					ic.sendKeyEvent(new KeyEvent(t, t, KeyEvent.ACTION_UP, kc, 0, 0,
							KeyCharacterMap.VIRTUAL_KEYBOARD, 0,
							KeyEvent.FLAG_SOFT_KEYBOARD | KeyEvent.FLAG_KEEP_TOUCH_MODE));
				}
				lastKeyDownCode = -1;
			}
		}
	};

	@Override
	public void onCreate() {
		super.onCreate();

		//android.os.Debug.waitForDebugger();
		Environment.initToastHandler();

		// 冷启动时在首次创建 WebView 之前应用已批准的外部 WebView 内核（失败自动回退系统 WebView）
		try { com.android.tvremoteime.browser.WebViewKernel.applyOnStartup(this); } catch (Throwable ignored) { }

		RemoteServerFileManager.resetBaseDir(this);
		startRemoteServer();
		DLNAUtils.startDLNAService(this.getApplicationContext());
		new AutoUpdateManager(this, this.handler);
		//xllib.DownloadManager.instance().init(this);

	}

	@Override
    public View onCreateInputView()  {
		if(Environment.needDebug){
			Environment.debug(TAG, "onCreateInputView.");
		}
    	mInputView = (ViewGroup)getLayoutInflater().inflate(R.layout.keyboard, null);

		// 每次重建键盘视图都固定为「大写」初始状态，避免重复触发 toggle 造成大小写翻转
		capsOn = true;
		btnCaps = mInputView.findViewById(R.id.btnCaps);
		qweLine = mInputView.findViewById(R.id.qweLine);
		asdLine = mInputView.findViewById(R.id.asdLine);
		zxcLine = mInputView.findViewById(R.id.zxcLine);

		helpDialog = mInputView.findViewById(R.id.helpDialog);
		qrCodeImage = helpDialog.findViewById(R.id.ivQRCode);
		addressView = helpDialog.findViewById(R.id.tvAddress);

		// 为ImageButton设置点击监听器
		btnCaps.setOnClickListener(this);
		mInputView.findViewById(R.id.btnDelete).setOnClickListener(this);
		mInputView.findViewById(R.id.btnSpace).setOnClickListener(this);
		mInputView.findViewById(R.id.btnEnter).setOnClickListener(this);
		mInputView.findViewById(R.id.btnHelp).setOnClickListener(this);
		mInputView.findViewById(R.id.btnClose).setOnClickListener(this);

		// 显式按初始状态刷新大小写按钮与字母，不再用 toggle 反转状态
		applyCapsState();

        return mInputView;
    }

	@Override
	public View onCreateCandidatesView() {
		if(Environment.needDebug){
			Environment.debug(TAG, "onCreateCandidatesView.");
		}
		return null;
	}

	@Override
	public int onStartCommand(Intent intent, int flags, int startId) {
		if(Environment.needDebug){
			Environment.debug(TAG, "onStartCommand.");
		}

		onStart(intent, startId);
		return START_STICKY;
	}

	@Override
	public void onStartInput(EditorInfo attribute, boolean restarting) {
		if(Environment.needDebug){
			Environment.debug(TAG, "onStartInput " + " inputType: "
					+ String.valueOf(attribute.inputType) + " Restarting:"
					+ String.valueOf(restarting));
		}
		super.onStartInput(attribute, restarting);
	}

	@Override
	public void onFinishInputView(boolean finishingInput) {
		if (Environment.needDebug) {
			Environment.debug(TAG, "onFinishInputView." + " finishingInput: "
					+ String.valueOf(finishingInput));
		}
		super.onFinishInputView(finishingInput);
	}

	@Override
	public void onFinishCandidatesView(boolean finishingInput) {
		if (Environment.needDebug) {
			Environment.debug(TAG, "onFinishCandidatesView." + " finishingInput: "
					+ String.valueOf(finishingInput));
		}
		super.onFinishCandidatesView(finishingInput);
	}

	@Override
	public boolean onEvaluateInputViewShown() {
		if (Environment.needDebug) {
			Environment.debug(TAG, "onEvaluateInputViewShown.");
		}
		super.onEvaluateInputViewShown();
		if(hideWindowByKey){
			hideWindowByKey = false;
			return hideWindowByKey;
		}
		EditorInfo editorInfo = getCurrentInputEditorInfo();
		return !(editorInfo == null || editorInfo.inputType == EditorInfo.TYPE_NULL);
	}

	@Override
	public boolean onEvaluateFullscreenMode() {
		if (Environment.needDebug) {
			Environment.debug(TAG, "onEvaluateFullscreenMode.");
		}
		return false;
	}

	private boolean isSendToAdbService(Object data){
		// ADB 通道的真实投递语义：仅当 ADB 已连接且命令已入队时才返回 true；
		// 未连接时 AdbUtil.sendData 仅触发后台建连（首次连接触发设备授权弹窗）并返回 false，
		// 调用方据此回退 IME / startActivity 后备通道，避免后备被短路成死代码。
		return AdbUtil.sendData(getApplicationContext(), data);
	}
	private void startRemoteServer(){
		do {
			mServer = new RemoteServer(RemoteServer.serverPort, this);
			mServer.setDataReceiver(new RemoteServer.DataReceiver() {
				@Override
				public void onKeyEventReceived(String keyCode, final int keyAction) {
					if(keyCode != null) {
						if("cls".equalsIgnoreCase(keyCode)){
							InputConnection ic = getCurrentInputConnection();
							if(ic != null) {
								ic.deleteSurroundingText(Integer.MAX_VALUE,Integer.MAX_VALUE);
								//ic.performContextMenuAction(android.R.id.selectAll);
								//ic.commitText("", 1);
							}
						}else {
							final int kc = KeyEvent.keyCodeFromString(keyCode);
							if(kc != KeyEvent.KEYCODE_UNKNOWN){
								if(mInputView != null && KeyEventUtils.isKeyboardFocusEvent(kc) && mInputView.isShown()){
									if(keyAction == KEY_ACTION_PRESSED || keyAction == KEY_ACTION_DOWN) {
										// 键盘焦点事件在本地处理（或回退 sendKeyCode 一次性 down+up），不参与 IME DOWN/UP 配对，
										// 因此清空配对状态并取消兜底，避免后续 UP 误发 IME 事件
										lastKeyDownCode = -1;
										lastKeyDownSentViaAdb = false;
										handler.removeCallbacks(keyAutoUpRunnable);
										handler.post(new Runnable() {
											@Override
											public void run() {
												if (!handleKeyboardFocusEvent(kc)) {
													if(!isSendToAdbService(kc)) sendKeyCode(kc);
												}
											}
										});
									}
								}
								else{
									long eventTime = SystemClock.uptimeMillis();
									InputConnection ic = getCurrentInputConnection();
									switch (keyAction) {
										case KEY_ACTION_PRESSED:
											if(!isSendToAdbService(kc)) sendKeyCode(kc);
											break;
										case KEY_ACTION_DOWN:
											if(isSendToAdbService(kc)) {
												// ADB 通道：shell:input keyevent N 自带 down+up，记录来源通道，
												// 后续 UP 不再补发 IME 事件，保证一次 DOWN 只触发一次、UP 不重复
												lastKeyDownCode = kc;
												lastKeyDownTime = SystemClock.uptimeMillis();
												lastKeyDownSentViaAdb = true;
												handler.removeCallbacks(keyAutoUpRunnable);
											} else {
												lastKeyDownSentViaAdb = false;
												if(ic != null) {
													ic.sendKeyEvent(new KeyEvent(eventTime, eventTime,
															KeyEvent.ACTION_DOWN, kc, 0, 0, KeyCharacterMap.VIRTUAL_KEYBOARD, 0,
															KeyEvent.FLAG_SOFT_KEYBOARD | KeyEvent.FLAG_KEEP_TOUCH_MODE));
													// 记录按键并启动超时兜底：防止前端 touchend 丢失导致 DOWN 后永远没有 UP
													lastKeyDownCode = kc;
													lastKeyDownTime = SystemClock.uptimeMillis();
													handler.removeCallbacks(keyAutoUpRunnable);
													handler.postDelayed(keyAutoUpRunnable, KEY_AUTO_UP_DELAY);
												}
											}
											break;
										case KEY_ACTION_UP:
											// 收到 UP，无条件取消超时兜底
											handler.removeCallbacks(keyAutoUpRunnable);
											// 只有「本次 DOWN 确实通过 IME 送过 DOWN」时才补发 UP，
											// 避免无输入连接时只发 UP 或与 ADB/焦点通道重复
											if(lastKeyDownSentViaAdb) {
												// 该按键 DOWN 走 ADB 通道时已自带 down+up，UP 不再向 IME 发送且不重复
												lastKeyDownSentViaAdb = false;
											} else if(ic != null && lastKeyDownCode == kc) {
												ic.sendKeyEvent(new KeyEvent(eventTime, eventTime,
													KeyEvent.ACTION_UP, kc, 0, 0, KeyCharacterMap.VIRTUAL_KEYBOARD, 0,
													KeyEvent.FLAG_SOFT_KEYBOARD | KeyEvent.FLAG_KEEP_TOUCH_MODE));
											}
											lastKeyDownCode = -1;
											break;
									}
								}
							}
						}
					}
				}

				@Override
				public void onTextReceived(String text) {
					if (text != null) {
						// 优先走 IME commitText（主线程，支持中文）；
						// 失败（IME 未激活 / 无输入连接）时回退 ADB 通道（仅 ASCII 可用）
						handler.post(new Runnable() {
							@Override
							public void run() {
								if (!commitText(text)) {
									isSendToAdbService(text);
								}
							}
						});
					}
				}
			});
			try {
				mServer.start();
				Environment.toastInHandler(this, getString(R.string.app_name)  + "远程服务已启动");
				Log.i(TAG, "远程服务创建成功！port=" + RemoteServer.serverPort);
				break;
			}catch (IOException ex){
				Log.e(TAG, "建立输入HTTP服务时出错", ex);
				RemoteServer.serverPort ++;
				mServer.stop();
			}
		}while (RemoteServer.serverPort < 9999);
	}

	private boolean commitText(String text){
		InputConnection ic = getCurrentInputConnection();
		boolean flag = false;
		if (ic != null){
			if(Environment.needDebug) {
				Environment.debug(TAG, "commitText:" + text);
			}
			if(text.length() > 1 && ic.beginBatchEdit()){
				flag = ic.commitText(text, 1);
				ic.endBatchEdit();
			}else{
				flag = ic.commitText(text, 1);
			}
		}
		return flag;
	}
	private void sendKeyCode(int keyCode){
		if(Environment.needDebug) {
			Environment.debug(TAG, "send-key-code:" + keyCode);
		}
		if(keyCode == KeyEvent.KEYCODE_HOME){
			// 优先通过 ADB 发送 HOME 键事件（后台 Service startActivity 在 Android 10+ 可能被拦截）
			if(!isSendToAdbService(KeyEvent.KEYCODE_HOME)) {
				// 拦截HOME键
				Intent i = new Intent(Intent.ACTION_MAIN);
				i.setFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
				i.addCategory(Intent.CATEGORY_HOME);
				try {
					this.startActivity(i);
				} catch (Exception ignore) { }
			}
		}else {
			sendDownUpKeyEvents(keyCode);
		}
	}
    
    public void onDestroy() {
		if (mServer != null && mServer.isStarting()){
            Log.i(TAG, "远程输入服务已停止！");
			mServer.stop();
		}
		DLNAUtils.stopDLNAService();
		HidKeyboard.getInstance().shutdown();
		AdbUtil.stop();
		Environment.toastInHandler(this, getString(R.string.app_name)  + "服务已停止");
    	super.onDestroy();    	
    }

	@Override
	public boolean onKeyDown(int keyCode, KeyEvent event) {
		if(handleKeyboardFocusEvent(keyCode)) return true;
		if (Environment.needDebug) {
			Environment.debug(TAG, "keydown-event:" + keyCode);
		}
		//同步软键盘状态处理代码：不处理以下按键事件则有可能物理键盘字符输入与软键盘的大小写状态不同步
		if(keyCode == KeyEvent.KEYCODE_CAPS_LOCK) capsOn = !capsOn;
		if ((keyCode >= KeyEvent.KEYCODE_0 && keyCode <= KeyEvent.KEYCODE_9)) {
			if(commitText(String.valueOf(keyCode - KeyEvent.KEYCODE_0))) return true;
		} else if (keyCode >= KeyEvent.KEYCODE_A && keyCode <= KeyEvent.KEYCODE_Z) {
			if (commitText(String.valueOf((char) ((capsOn ? 65 : 97) + keyCode - KeyEvent.KEYCODE_A))))
				return true;
		}
		return super.onKeyDown(keyCode, event);
	}

	private boolean handleKeyboardFocusEvent(int keyCode){
		if(mInputView != null) {
			if (Environment.needDebug) {
				Environment.debug(TAG, "handleKeyboardFocusEvent:" + keyCode);
			}
			switch (keyCode) {
				case KeyEvent.KEYCODE_DPAD_UP:
				case KeyEvent.KEYCODE_DPAD_DOWN:
				case KeyEvent.KEYCODE_DPAD_LEFT:
				case KeyEvent.KEYCODE_DPAD_RIGHT:
					if(mInputView.isShown()) {
						requestNextButtonFocus(keyCode);
						return true;
					}
					break;
				case KeyEvent.KEYCODE_ENTER:
				case KeyEvent.KEYCODE_DPAD_CENTER:
					if (mInputView.isShown() && focusedView != null) {
						clickButtonByKey(focusedView);
						return true;
					}
					break;
				case KeyEvent.KEYCODE_CAPS_LOCK:
					toggleCapsState(true);
					return true;
				case KeyEvent.KEYCODE_ESCAPE:
				case KeyEvent.KEYCODE_BACK:
					if (mInputView.isShown()){
						if(helpDialog != null && helpDialog.isShown()){
							helpDialog.setVisibility(View.GONE);
						}else {
							this.finishInput();
						}
						return true;
					}
					break;
			}
		}
		return false;
	}

	private void requestNextButtonFocus(int keyCode){
		if(focusedView == null){
			focusedView =  ((LinearLayout)mInputView.getChildAt(0)).getChildAt(0);
		}else {
			LinearLayout container = (LinearLayout)focusedView.getParent();
			int rootInde = mInputView.indexOfChild(container);
			int index = container.indexOfChild(focusedView);
			boolean isLasted = container.getChildCount() == (index + 1);
			switch (keyCode) {
				case KeyEvent.KEYCODE_DPAD_UP:
					rootInde --;
					if(rootInde < 0) rootInde = mInputView.getChildCount() - 2;
					container = (LinearLayout)mInputView.getChildAt(rootInde);
					if(index >= container.getChildCount()) index = isLasted ? container.getChildCount() - 1 : 0;
					break;
				case KeyEvent.KEYCODE_DPAD_DOWN:
					rootInde ++;
					if(rootInde >= (mInputView.getChildCount() - 1)) rootInde = 0;
					container = (LinearLayout)mInputView.getChildAt(rootInde);
					if(index >= container.getChildCount()) index = isLasted ? container.getChildCount() - 1 :  0;
					break;
				case KeyEvent.KEYCODE_DPAD_LEFT:
					index --;
					if(index < 0){
						rootInde --;
						if(rootInde < 0) rootInde = mInputView.getChildCount() - 2;
						container = (LinearLayout)mInputView.getChildAt(rootInde);
						index = container.getChildCount() - 1;
					}
					break;
				case KeyEvent.KEYCODE_DPAD_RIGHT:
					index ++;
					if(index >= container.getChildCount()){
						rootInde ++;
						if(rootInde >= (mInputView.getChildCount() - 1)) rootInde = 0;
						container = (LinearLayout)mInputView.getChildAt(rootInde);
						index = 0;
					}
					break;
			}
			focusedView = container.getChildAt(index);
		}

		focusedView.requestFocus();
		focusedView.requestFocusFromTouch();
	}
	private void finishInput(){
		this.requestHideSelf(0);
	}
	private void clickButtonByKey(final View v){
		int id = v.getId();
		if (id == R.id.btnCaps) {
			v.setBackgroundResource(capsOn ? R.drawable.key_special_on : R.drawable.key_special_off);
		} else if (id == R.id.btnClose) {
			this.hideWindowByKey = true;
			this.finishInput();
			return;
		} else {
			v.setBackgroundResource(R.drawable.key_modern);
		}
		clickButton(v, false);
		handler.postDelayed(new Runnable() {
			@Override
			public void run() {
				if(v == btnCaps){
					v.setBackgroundResource(capsOn ? R.drawable.key_special_on : R.drawable.key_special_off);
				}else{
					v.setBackgroundResource(R.drawable.key_modern);
				}
				v.requestFocus();
			}
		}, 200);
	}
	private void clickButton(View v, boolean resetCapsButtonState){
		if(v instanceof Button){
			if(v.getId() == R.id.btnClose){
				this.finishInput();
			}else {
				commitText(((Button) v).getText().toString());
			}
		}else if(v instanceof ImageButton){
			int id = v.getId();
			if (id == R.id.btnEnter) {
				sendKeyCode(KeyEvent.KEYCODE_ENTER);
			} else if (id == R.id.btnSpace) {
				sendKeyCode(KeyEvent.KEYCODE_SPACE);
			} else if (id == R.id.btnDelete) {
				sendKeyCode(KeyEvent.KEYCODE_DEL);
			} else if (id == R.id.btnCaps) {
				toggleCapsState(resetCapsButtonState);
			} else if (id == R.id.btnHelp) {
				showHelpDialog();
			}
		}
	}
	@Override
	public void onClick(View v) {
		clickButton(v, true);
		if(v.getId() != R.id.btnClose) {
			v.requestFocusFromTouch();
			focusedView = v;
		}
	}

	private void toggleCapsState(boolean resetCapsButtonState){
		capsOn = !capsOn;
		if(resetCapsButtonState)
			btnCaps.setBackgroundResource(capsOn ? R.drawable.key_special_on : R.drawable.key_special_off);
		resetButtonChar(qweLine);
		resetButtonChar(asdLine);
		resetButtonChar(zxcLine);
	}
	// 按当前 capsOn 状态显式刷新大小写按钮与字母，不改变 capsOn 值
	private void applyCapsState(){
		if(btnCaps != null)
			btnCaps.setBackgroundResource(capsOn ? R.drawable.key_special_on : R.drawable.key_special_off);
		resetButtonChar(qweLine);
		resetButtonChar(asdLine);
		resetButtonChar(zxcLine);
	}
	private void resetButtonChar(LinearLayout layout){
		for(int i =0; i<layout.getChildCount(); i++){
			View v = layout.getChildAt(i);
			if(v instanceof Button){
				Button b = (Button)v;
				if(capsOn){
					b.setText(b.getText().toString().toUpperCase());
				}else{
					b.setText(b.getText().toString().toLowerCase());
				}
			}
		}
	}

	private void showHelpDialog(){
		if(mServer == null) return;

        if(addressView.getText().length() == 0) {
            String version = AppPackagesHelper.getCurrentPackageVersion(this);
            TextView title = helpDialog.findViewById(R.id.title);
            title.setText(title.getText() + " " + version);
            String address = mServer.getServerAddress();
            addressView.setText(address);
            qrCodeImage.setImageBitmap(QRCodeGen.generateBitmap(address, 300, 300));
        }

		helpDialog.setVisibility(View.VISIBLE);
	}

}
