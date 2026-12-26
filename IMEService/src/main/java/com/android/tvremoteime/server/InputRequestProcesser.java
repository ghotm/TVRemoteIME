package com.android.tvremoteime.server;

import android.content.Context;

import com.android.tvremoteime.IMEService;

import java.util.Map;

import fi.iki.elonen.NanoHTTPD;

/**
 * Created by kingt on 2018/1/7.
 */

public class InputRequestProcesser implements RequestProcesser {
    private Context context;
    private RemoteServer remoteServer;

    public InputRequestProcesser(Context context, RemoteServer remoteServer){
        this.context = context;
        this.remoteServer = remoteServer;
    }

    @Override
    public boolean isRequest(NanoHTTPD.IHTTPSession session, String fileName) {
        if(session.getMethod() == NanoHTTPD.Method.POST){
            switch (fileName) {
                case "/text":
                case "/key":
                case "/keydown":
                case "/keyup":
                case "/keycombined":
                    return true;
            }
        }
        return false;
    }

    @Override
    public NanoHTTPD.Response doResponse(NanoHTTPD.IHTTPSession session, String fileName, Map<String, String> params, Map<String, String> files) {
        RemoteServer.DataReceiver mDataReceiver = remoteServer.getDataReceiver();
        switch (fileName) {
            case "/text":
                if (params.get("text") != null && mDataReceiver != null) {
                    mDataReceiver.onTextReceived(params.get("text"));
                }
                return RemoteServer.createPlainTextResponse(NanoHTTPD.Response.Status.OK,"ok");
            case "/key":
                if (params.get("code") != null && mDataReceiver != null) {
                    mDataReceiver.onKeyEventReceived(params.get("code"), IMEService.KEY_ACTION_PRESSED);
                }
                return RemoteServer.createPlainTextResponse(NanoHTTPD.Response.Status.OK,"ok");
            case "/keyup":
                if (params.get("code") != null && mDataReceiver != null) {
                    mDataReceiver.onKeyEventReceived(params.get("code"), IMEService.KEY_ACTION_UP);
                }
                return RemoteServer.createPlainTextResponse(NanoHTTPD.Response.Status.OK,"ok");
            case "/keydown":
                if (params.get("code") != null && mDataReceiver != null) {
                    mDataReceiver.onKeyEventReceived(params.get("code"), IMEService.KEY_ACTION_DOWN);
                }
                return RemoteServer.createPlainTextResponse(NanoHTTPD.Response.Status.OK,"ok");
            case "/keycombined":
                return handleCombined(params);
            default:
                return RemoteServer.createPlainTextResponse(NanoHTTPD.Response.Status.NOT_FOUND, "Error 404, file not found.");
        }
    }

    /**
     * 组合键：POST /keycombined { code: 主键 Android keycode, modifiers: 逗号分隔的修饰键名或键值 }
     * modifiers 可传 ctrl/alt/shift/meta（或 Android 键值 113/57/59/117 等）。
     * 通过虚拟 HID 键盘（hid -）发送真实的「修饰键按住 + 主键按下/释放」报告；
     * 虚拟键盘不可用时回退到普通 /key 单键通道。
     * 返回纯文本 "ok"（已发送）或 "fallback"（已回退单键）或 "error:原因"。
     */
    private NanoHTTPD.Response handleCombined(Map<String, String> params) {
        String codeStr = params.get("code");
        if (codeStr == null || codeStr.trim().isEmpty()) {
            return RemoteServer.createPlainTextResponse(NanoHTTPD.Response.Status.OK, "error:缺少 code");
        }
        int keyCode;
        try {
            keyCode = Integer.parseInt(codeStr.trim());
        } catch (NumberFormatException e) {
            return RemoteServer.createPlainTextResponse(NanoHTTPD.Response.Status.OK, "error:code 无效");
        }
        int modifier = 0;
        String mods = params.get("modifiers");
        if (mods != null) {
            for (String part : mods.split(",")) {
                String p = part.trim().toLowerCase();
                if (p.isEmpty()) continue;
                switch (p) {
                    case "ctrl": case "control": modifier |= com.android.tvremoteime.adb.HidKeyboard.MOD_CTRL; break;
                    case "alt": modifier |= com.android.tvremoteime.adb.HidKeyboard.MOD_ALT; break;
                    case "shift": modifier |= com.android.tvremoteime.adb.HidKeyboard.MOD_SHIFT; break;
                    case "meta": case "win": case "gui": modifier |= com.android.tvremoteime.adb.HidKeyboard.MOD_WIN; break;
                    default:
                        try {
                            modifier |= com.android.tvremoteime.adb.HidKeyMap.modifierOf(Integer.parseInt(p));
                        } catch (NumberFormatException ignored) { }
                        break;
                }
            }
        }
        int usage = com.android.tvremoteime.adb.HidKeyMap.usageOf(keyCode);
        // 修饰键本身单独按（没有主键）：发 modifier-only 报告。
        // 若 keyCode 本身是修饰键（无其余修饰键），则先作为自修饰键处理，不再走下方无映射回退。
        boolean selfModifierOnly = false;
        if (modifier == 0) {
            int selfMod = com.android.tvremoteime.adb.HidKeyMap.modifierOf(keyCode);
            if (selfMod != 0) {
                modifier = selfMod;
                usage = 0;
                selfModifierOnly = true;
            }
        }
        // 无 HID 映射键（主页/返回/音量/静音/菜单/* 等）：无论是否锁定修饰键，都丢弃修饰键回退普通单键通道
        if (usage == 0 && !selfModifierOnly) {
            RemoteServer.DataReceiver fallbackReceiver = remoteServer.getDataReceiver();
            if (fallbackReceiver != null && keyCode != 0) {
                fallbackReceiver.onKeyEventReceived(String.valueOf(keyCode), IMEService.KEY_ACTION_PRESSED);
                return RemoteServer.createPlainTextResponse(NanoHTTPD.Response.Status.OK, "fallback");
            }
            return RemoteServer.createPlainTextResponse(NanoHTTPD.Response.Status.OK, "error:该键不支持组合键（无 HID 映射）");
        }
        boolean sent = com.android.tvremoteime.adb.HidKeyboard.getInstance()
                .send(this.context, modifier, usage);
        if (sent) {
            return RemoteServer.createPlainTextResponse(NanoHTTPD.Response.Status.OK, "ok");
        }
        // 回退：没有 HID 键盘时（或发送失败）用普通单键 /key 通道发送主键
        RemoteServer.DataReceiver receiver = remoteServer.getDataReceiver();
        if (receiver != null && keyCode != 0) {
            receiver.onKeyEventReceived(String.valueOf(keyCode), IMEService.KEY_ACTION_PRESSED);
            return RemoteServer.createPlainTextResponse(NanoHTTPD.Response.Status.OK, "fallback");
        }
        return RemoteServer.createPlainTextResponse(NanoHTTPD.Response.Status.OK, "error:虚拟键盘不可用");
    }
}
