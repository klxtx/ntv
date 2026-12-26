package xiao.bu.tv;

import android.app.Activity;
import android.app.Dialog;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.StateListDrawable;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;

/**
 * 「偏好设置 → 测试频道」的 4 位密码输入框。
 *
 * <p>遥控器优先：自带数字键盘（也能用遥控器数字键直接输入），全部按键可 D-pad 聚焦；
 * 手机上点按同样可用。输入满 4 位自动提交，也可以点“确定”。</p>
 */
final class TestChannelDialog {

    interface Listener {
        /** 用户提交了 4 位密码；耗时操作由宿主在后台做，结果通过 {@link Handle} 回写。 */
        void onSubmit(String code);

        /** 用户要求清除已保存的测试频道。 */
        void onClear();
    }

    /** 对话框句柄：宿主用它回写验证进度/结果。 */
    static final class Handle {
        private final Dialog dialog;
        private final TextView status;
        private final TextView[] boxes;
        private final LinearLayout keypad;
        private final String initial;
        private TextView clearLink;
        private String value;
        private boolean busy;

        Handle(Dialog dialog, TextView status, TextView[] boxes, LinearLayout keypad,
                String initial) {
            this.dialog = dialog;
            this.status = status;
            this.boxes = boxes;
            this.keypad = keypad;
            this.initial = initial == null ? "" : initial;
            this.value = this.initial;
            render();
        }

        String value() {
            return value;
        }

        void append(String digit) {
            if (busy || value.length() >= 4) return;
            value = value + digit;
            render();
        }

        void backspace() {
            if (busy || value.length() == 0) return;
            value = value.substring(0, value.length() - 1);
            render();
        }

        void clear() {
            if (busy) return;
            value = "";
            render();
        }

        void setBusy(boolean busy, String message) {
            this.busy = busy;
            setEnabled(keypad, !busy);
            if (clearLink != null) setEnabled(clearLink, !busy);
            if (message != null) status.setText(message);
            status.setTextColor(busy ? 0xFF9AA7B4 : 0xFFFF6B6B);
            render();
        }

        void setStatus(String message, boolean error) {
            status.setText(message == null ? "" : message);
            status.setTextColor(error ? 0xFFFF6B6B : 0xFF7DD3A0);
        }

        void dismiss() {
            try {
                dialog.dismiss();
            } catch (RuntimeException ignored) {
            }
        }

        boolean isBusy() {
            return busy;
        }

        private void render() {
            for (int i = 0; i < boxes.length; i++) {
                boolean filled = i < value.length();
                boxes[i].setText(filled ? String.valueOf(value.charAt(i)) : "");
                boxes[i].setBackground(boxBackground(i == value.length() && !busy,
                        boxes[i].getResources().getDisplayMetrics().density));
            }
        }

        private static void setEnabled(View view, boolean enabled) {
            view.setEnabled(enabled);
            view.setAlpha(enabled ? 1f : 0.45f);
            if (view instanceof ViewGroup) {
                ViewGroup group = (ViewGroup) view;
                for (int i = 0; i < group.getChildCount(); i++)
                    setEnabled(group.getChildAt(i), enabled);
            }
        }
    }

    private TestChannelDialog() {
    }

    static Handle show(Activity activity, String savedCode, final Listener listener) {
        return show(activity, savedCode, "测试频道",
                "输入 4 位数字密码，加载该密码对应的测试源", listener);
    }

    /** 自定义标题/提示的版本（点播源解锁等场景复用同一套键盘）。 */
    static Handle show(Activity activity, String savedCode, String titleText,
                       String hintText, final Listener listener) {
        float density = activity.getResources().getDisplayMetrics().density;
        int pad = dp(density, 20);

        LinearLayout panel = new LinearLayout(activity);
        panel.setOrientation(LinearLayout.VERTICAL);
        panel.setPadding(pad, pad, pad, dp(density, 14));
        panel.setBackground(rounded(0xF2_161B22, dp(density, 18), 0x33_FFFFFF, dp(density, 1)));

        TextView title = text(activity, titleText == null ? "测试频道" : titleText, 20, 0xFFF3F6F9);
        title.setTypeface(title.getTypeface(), android.graphics.Typeface.BOLD);
        panel.addView(title);

        TextView hint = text(activity, hintText == null
                ? "输入 4 位数字密码，加载该密码对应的测试源" : hintText, 13, 0xFF9AA7B4);
        hint.setPadding(0, dp(density, 6), 0, dp(density, 14));
        panel.addView(hint);

        // ---- 4 个数字格 ----
        LinearLayout codeRow = new LinearLayout(activity);
        codeRow.setOrientation(LinearLayout.HORIZONTAL);
        codeRow.setGravity(Gravity.CENTER);
        TextView[] boxes = new TextView[4];
        for (int i = 0; i < 4; i++) {
            TextView box = text(activity, "", 24, 0xFFF3F6F9);
            box.setGravity(Gravity.CENTER);
            box.setTypeface(box.getTypeface(), android.graphics.Typeface.BOLD);
            LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(
                    0, dp(density, 52), 1f);
            params.setMargins(dp(density, 5), 0, dp(density, 5), 0);
            box.setLayoutParams(params);
            box.setBackground(boxBackground(false, density));
            boxes[i] = box;
            codeRow.addView(box);
        }
        panel.addView(codeRow);

        final TextView status = text(activity, " ", 13, 0xFF9AA7B4);
        status.setPadding(0, dp(density, 10), 0, dp(density, 12));
        status.setGravity(Gravity.CENTER);
        panel.addView(status);

        // ---- 数字键盘 ----
        LinearLayout keypad = new LinearLayout(activity);
        keypad.setOrientation(LinearLayout.VERTICAL);
        panel.addView(keypad);

        final Dialog dialog = new Dialog(activity, android.R.style.Theme_Translucent_NoTitleBar);
        final Handle handle = new Handle(dialog, status, boxes, keypad, "");
        if (savedCode != null && savedCode.length() == 4)
            handle.setStatus("当前已保存：" + savedCode + "（可直接重新验证）", false);

        String[][] keys = {
                {"1", "2", "3"},
                {"4", "5", "6"},
                {"7", "8", "9"},
                {"clear", "0", "del"}
        };
        for (String[] rowKeys : keys) {
            LinearLayout row = new LinearLayout(activity);
            row.setOrientation(LinearLayout.HORIZONTAL);
            for (final String key : rowKeys) {
                TextView keyView = key(activity, keyLabel(key), density);
                keyView.setOnClickListener(v -> {
                    if (handle.isBusy()) return;
                    if ("clear".equals(key)) {
                        handle.clear();
                    } else if ("del".equals(key)) {
                        handle.backspace();
                    } else {
                        handle.append(key);
                        if (handle.value().length() == 4) submit(handle, listener);
                    }
                });
                row.addView(keyView);
            }
            keypad.addView(row);
        }

        // ---- 底部按钮 ----
        LinearLayout actions = new LinearLayout(activity);
        actions.setOrientation(LinearLayout.HORIZONTAL);
        actions.setPadding(0, dp(density, 12), 0, 0);

        final boolean hasSaved = savedCode != null && savedCode.length() == 4;
        TextView clearLink = null;
        if (hasSaved) {
            clearLink = key(activity, "清除", density);
            clearLink.setOnClickListener(v -> {
                if (handle.isBusy()) return;
                listener.onClear();
            });
            actions.addView(clearLink);
            handle.clearLink = clearLink;
        }

        TextView cancel = key(activity, "取消", density);
        cancel.setOnClickListener(v -> handle.dismiss());
        actions.addView(cancel);

        TextView confirm = key(activity, "确定", density);
        confirm.setTextColor(0xFFFFFFFF);
        confirm.setBackground(keyBackground(0xFF1D4ED8, density));
        confirm.setOnClickListener(v -> submit(handle, listener));
        actions.addView(confirm);
        panel.addView(actions);

        // 遥控器数字键直接输入（只吃数字与删除，方向键/确认键留给按键本身，
        // 否则“取消”“删除”这些按钮永远按不下去）
        dialog.setOnKeyListener((d, keyCode, event) -> {
            if (event.getAction() != KeyEvent.ACTION_DOWN) return false;
            if (keyCode >= KeyEvent.KEYCODE_0 && keyCode <= KeyEvent.KEYCODE_9) {
                handle.append(String.valueOf(keyCode - KeyEvent.KEYCODE_0));
                if (handle.value().length() == 4) submit(handle, listener);
                return true;
            }
            if (keyCode == KeyEvent.KEYCODE_DEL) {
                handle.backspace();
                return true;
            }
            return false;
        });

        FrameLayout root = new FrameLayout(activity);
        root.setBackgroundColor(0x99000000);
        FrameLayout.LayoutParams panelParams = new FrameLayout.LayoutParams(
                Math.min((int) (activity.getResources().getDisplayMetrics().widthPixels * 0.9f),
                        dp(density, 460)),
                ViewGroup.LayoutParams.WRAP_CONTENT);
        panelParams.gravity = Gravity.CENTER;
        root.addView(panel, panelParams);
        root.setOnClickListener(v -> { });

        dialog.setContentView(root);
        Window window = dialog.getWindow();
        if (window != null) {
            window.setLayout(WindowManager.LayoutParams.MATCH_PARENT,
                    WindowManager.LayoutParams.MATCH_PARENT);
            window.setBackgroundDrawableResource(android.R.color.transparent);
        }
        dialog.setCanceledOnTouchOutside(false);
        dialog.show();

        // 首个数字键优先获得焦点，遥控器一进就能按
        final TextView[] firstKey = {null};
        for (int i = 0; i < keypad.getChildCount(); i++) {
            View row = keypad.getChildAt(i);
            if (row instanceof LinearLayout && ((LinearLayout) row).getChildCount() > 0) {
                firstKey[0] = (TextView) ((LinearLayout) row).getChildAt(0);
                break;
            }
        }
        if (firstKey[0] != null) firstKey[0].requestFocus();
        return handle;
    }

    private static void submit(Handle handle, Listener listener) {
        if (handle.isBusy()) return;
        String value = handle.value();
        if (!value.matches("\\d{4}")) {
            handle.setStatus("请输入 4 位数字", true);
            return;
        }
        listener.onSubmit(value);
    }

    private static String keyLabel(String key) {
        if ("clear".equals(key)) return "清空";
        if ("del".equals(key)) return "删除";
        return key;
    }

    private static TextView text(Activity activity, String content, int sizeSp, int color) {
        TextView view = new TextView(activity);
        view.setText(content);
        view.setTextSize(sizeSp);
        view.setTextColor(color);
        view.setIncludeFontPadding(false);
        return view;
    }

    private static TextView key(Activity activity, String label, float density) {
        TextView view = text(activity, label, 18, 0xFFE7ECF2);
        view.setGravity(Gravity.CENTER);
        view.setFocusable(true);
        view.setFocusableInTouchMode(false);
        view.setClickable(true);
        view.setBackground(keyBackground(0xFF2B323C, density));
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(
                0, dp(density, 46), 1f);
        int gap = dp(density, 5);
        params.setMargins(gap, gap, gap, gap);
        view.setLayoutParams(params);
        return view;
    }

    private static StateListDrawable keyBackground(int baseColor, float density) {
        StateListDrawable states = new StateListDrawable();
        states.addState(new int[] {android.R.attr.state_pressed},
                rounded(0xFF60A5FA, dp(density, 9), 0, 0));
        states.addState(new int[] {android.R.attr.state_focused},
                rounded(0xFF3B82F6, dp(density, 9), 0x66_FFFFFF, dp(density, 1)));
        states.addState(new int[] {}, rounded(baseColor, dp(density, 9), 0x22_FFFFFF, dp(density, 1)));
        return states;
    }

    private static GradientDrawable boxBackground(boolean active, float density) {
        return rounded(active ? 0xFF1C2430 : 0xFF212833, dp(density, 10),
                active ? 0xFF3B82F6 : 0xFF3D4A5C, dp(density, 1.5f));
    }

    private static GradientDrawable rounded(int fill, int radius, int strokeColor, int strokeWidth) {
        GradientDrawable drawable = new GradientDrawable();
        drawable.setShape(GradientDrawable.RECTANGLE);
        drawable.setColor(fill);
        drawable.setCornerRadius(radius);
        if (strokeWidth > 0) drawable.setStroke(strokeWidth, strokeColor);
        return drawable;
    }

    private static int dp(float density, float value) {
        return Math.round(value * density);
    }
}
