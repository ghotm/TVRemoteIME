package com.android.tvremoteime.adb;

import android.view.KeyEvent;

/**
 * Android KeyEvent 键值 → USB HID Keyboard Usage（HID Usage Page 0x07）映射。
 * 供虚拟 HID 键盘（HidKeyboard）使用，把现有 /key 的 Android 键值转换成 HID 报告键值。
 * 未覆盖的键值返回 0。
 */
public final class HidKeyMap {
    private HidKeyMap() {
    }

    private static final int[] MAP = new int[300];

    private static void put(int keyCode, int usage) {
        if (keyCode >= 0 && keyCode < MAP.length) MAP[keyCode] = usage;
    }

    static {
        // 字母 A-Z（Android KEYCODE_A=29 … Z=54；HID A=0x04 … Z=0x1D）
        for (int i = 0; i < 26; i++) put(KeyEvent.KEYCODE_A + i, 0x04 + i);
        // 数字 0-9（Android KEYCODE_0=7 … 9=16；HID 1=0x1E … 9=0x26，0=0x27）
        put(KeyEvent.KEYCODE_1, 0x1E); put(KeyEvent.KEYCODE_2, 0x1F);
        put(KeyEvent.KEYCODE_3, 0x20); put(KeyEvent.KEYCODE_4, 0x21);
        put(KeyEvent.KEYCODE_5, 0x22); put(KeyEvent.KEYCODE_6, 0x23);
        put(KeyEvent.KEYCODE_7, 0x24); put(KeyEvent.KEYCODE_8, 0x25);
        put(KeyEvent.KEYCODE_9, 0x26); put(KeyEvent.KEYCODE_0, 0x27);
        // 功能键与编辑键
        put(KeyEvent.KEYCODE_ENTER, 0x28);
        put(KeyEvent.KEYCODE_DPAD_CENTER, 0x28);
        put(KeyEvent.KEYCODE_ESCAPE, 0x29);
        put(KeyEvent.KEYCODE_DEL, 0x2A);          // 退格
        put(KeyEvent.KEYCODE_TAB, 0x2B);
        put(KeyEvent.KEYCODE_SPACE, 0x2C);
        put(KeyEvent.KEYCODE_MINUS, 0x2D);
        put(KeyEvent.KEYCODE_EQUALS, 0x2E);
        put(KeyEvent.KEYCODE_LEFT_BRACKET, 0x2F);
        put(KeyEvent.KEYCODE_RIGHT_BRACKET, 0x30);
        put(KeyEvent.KEYCODE_BACKSLASH, 0x31);
        put(KeyEvent.KEYCODE_SEMICOLON, 0x33);
        put(KeyEvent.KEYCODE_APOSTROPHE, 0x34);
        put(KeyEvent.KEYCODE_GRAVE, 0x35);
        put(KeyEvent.KEYCODE_COMMA, 0x36);
        put(KeyEvent.KEYCODE_PERIOD, 0x37);
        put(KeyEvent.KEYCODE_SLASH, 0x38);
        put(KeyEvent.KEYCODE_CAPS_LOCK, 0x39);
        // F1-F12
        for (int i = 0; i < 12; i++) put(KeyEvent.KEYCODE_F1 + i, 0x3A + i);
        put(KeyEvent.KEYCODE_SYSRQ, 0x46);
        put(KeyEvent.KEYCODE_SCROLL_LOCK, 0x47);
        put(KeyEvent.KEYCODE_BREAK, 0x48);
        put(KeyEvent.KEYCODE_INSERT, 0x49);
        put(KeyEvent.KEYCODE_MOVE_HOME, 0x4A);
        put(KeyEvent.KEYCODE_PAGE_UP, 0x4B);
        put(KeyEvent.KEYCODE_FORWARD_DEL, 0x4C);
        put(KeyEvent.KEYCODE_MOVE_END, 0x4D);
        put(KeyEvent.KEYCODE_PAGE_DOWN, 0x4E);
        put(KeyEvent.KEYCODE_DPAD_RIGHT, 0x4F);
        put(KeyEvent.KEYCODE_DPAD_LEFT, 0x50);
        put(KeyEvent.KEYCODE_DPAD_DOWN, 0x51);
        put(KeyEvent.KEYCODE_DPAD_UP, 0x52);
        put(KeyEvent.KEYCODE_NUM_LOCK, 0x53);
        put(KeyEvent.KEYCODE_NUMPAD_DIVIDE, 0x54);
        put(KeyEvent.KEYCODE_NUMPAD_MULTIPLY, 0x55);
        put(KeyEvent.KEYCODE_NUMPAD_SUBTRACT, 0x56);
        put(KeyEvent.KEYCODE_NUMPAD_ADD, 0x57);
        put(KeyEvent.KEYCODE_NUMPAD_ENTER, 0x58);
        for (int i = 0; i < 9; i++) put(KeyEvent.KEYCODE_NUMPAD_1 + i, 0x59 + i);
        put(KeyEvent.KEYCODE_NUMPAD_0, 0x62);
        put(KeyEvent.KEYCODE_NUMPAD_DOT, 0x63);
        // 修饰键（单独按下时作为修饰位，不作为 usage）
        put(KeyEvent.KEYCODE_CTRL_LEFT, 0xE0);
        put(KeyEvent.KEYCODE_SHIFT_LEFT, 0xE1);
        put(KeyEvent.KEYCODE_ALT_LEFT, 0xE2);
        put(KeyEvent.KEYCODE_META_LEFT, 0xE3);
        put(KeyEvent.KEYCODE_CTRL_RIGHT, 0xE4);
        put(KeyEvent.KEYCODE_SHIFT_RIGHT, 0xE5);
        put(KeyEvent.KEYCODE_ALT_RIGHT, 0xE6);
        put(KeyEvent.KEYCODE_META_RIGHT, 0xE7);
    }

    /** Android 键值 → HID usage；无映射返回 0 */
    public static int usageOf(int keyCode) {
        if (keyCode < 0 || keyCode >= MAP.length) return 0;
        return MAP[keyCode];
    }

    /** 判断该键值是否为修饰键（Ctrl/Shift/Alt/Win）并返回 HID 修饰位掩码（无则 0） */
    public static int modifierOf(int keyCode) {
        switch (keyCode) {
            case KeyEvent.KEYCODE_CTRL_LEFT:
            case KeyEvent.KEYCODE_CTRL_RIGHT:
                return HidKeyboard.MOD_CTRL;
            case KeyEvent.KEYCODE_SHIFT_LEFT:
            case KeyEvent.KEYCODE_SHIFT_RIGHT:
                return HidKeyboard.MOD_SHIFT;
            case KeyEvent.KEYCODE_ALT_LEFT:
            case KeyEvent.KEYCODE_ALT_RIGHT:
                return HidKeyboard.MOD_ALT;
            case KeyEvent.KEYCODE_META_LEFT:
            case KeyEvent.KEYCODE_META_RIGHT:
                return HidKeyboard.MOD_WIN;
            default:
                return 0;
        }
    }
}
