package xiao.bu.tv;

import android.app.Activity;
import android.content.Context;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.StateListDrawable;
import android.os.Build;
import android.text.Editable;
import android.text.method.PasswordTransformationMethod;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.inputmethod.InputMethodManager;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.util.ArrayList;
import java.util.List;

/**
 * TV / 盒子专用的屏内软键盘，用遥控器方向键 + 确认键输入，完全不依赖系统 IME。
 *
 * 为什么需要它：不少电视和盒子根本没有可用输入法，或者系统策略禁止第三方 IME 弹窗，
 * 表现为遥控器按确认没反应、光标在那儿但一个字都打不进去。系统 IME 这条路在 TV 上
 * 不可靠，所以在应用内自绘一套键盘，字符直接写进 EditText。
 *
 * 字符覆盖密码可能用到的全部可见 ASCII：
 *   数字 0-9、小写 a-z、大写 A-Z（⇧ 切换）、32 个符号（"符号"页切过去）。
 *
 * 交互：
 *   - 方向键在键位间移动，确认键输入，BACK 收起键盘（不退出登录页）
 *   - 显示期间表单区域不可获得焦点，遥控器不会误跑到输入框里
 *   - 触屏设备不启用本键盘，仍走系统 IME（手机上的正常体验不受影响）
 */
public class RemoteKeyboardPanel {

    /** 键盘收起时回调，调用方据此把表单位置复位。 */
    public interface OnHiddenListener {
        void onHidden();
    }

    private static final int ROW_HEIGHT_DP = 44;
    private static final int MAX_WIDTH_DP   = 760;
    private static final int ROWS           = 5;
    private static final int PAD_DP         = 8;
    private static final int GAP_DP         = 3;

    private static final int COLOR_KEY        = 0xFF2B323C;
    private static final int COLOR_KEY_FOCUS  = 0xFF3B82F6;
    private static final int COLOR_KEY_PRESS  = 0xFF60A5FA;
    private static final int COLOR_ACTION     = 0xFF374151;
    private static final int COLOR_PRIMARY    = 0xFF1D4ED8;

    private final Activity activity;
    private final FrameLayout host;
    private final ViewGroup formBox;
    private final OnHiddenListener hiddenListener;

    private FrameLayout container;
    private LinearLayout pageLetters;
    private LinearLayout pageSymbols;

    private final List<TextView> letterKeys = new ArrayList<TextView>();
    private final List<TextView> caseKeys   = new ArrayList<TextView>();

    private EditText target;
    private TextView shiftKey;
    private TextView revealKey;

    private boolean shifted = false;
    private boolean showing = false;

    /**
     * @param activity      宿主 Activity
     * @param host          键盘挂载容器（登录页那个全屏 FrameLayout）
     * @param formBox       键盘弹起时需要上移的表单容器，可为 null
     * @param hiddenListener 收起回调，可为 null
     */
    public RemoteKeyboardPanel(Activity activity, FrameLayout host, ViewGroup formBox,
                               OnHiddenListener hiddenListener) {
        this.activity = activity;
        this.host = host;
        this.formBox = formBox;
        this.hiddenListener = hiddenListener;
    }

    public boolean isShowing() {
        return showing && container != null && container.getParent() != null;
    }

    /** 打开键盘并绑定到目标输入框。重复调用只切换目标，不重建视图。 */
    public void show(EditText input) {
        if (input == null || host == null || activity.isFinishing()) return;
        target = input;
        hideSystemIme(input);

        if (container == null) build();

        if (container.getParent() == null) {
            FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(
                    panelWidthPx(), keyboardHeightPx());
            lp.gravity = Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL;
            lp.bottomMargin = dp(PAD_DP);
            host.addView(container, lp);
        }
        container.setVisibility(View.VISIBLE);
        showing = true;

        // 表单整块禁用焦点：遥控器方向键只在键盘里走，不会跑回输入框
        if (formBox != null) {
            formBox.setDescendantFocusability(ViewGroup.FOCUS_BLOCK_DESCENDANTS);
            formBox.setTranslationY(-keyboardHeightPx() / 2f);
        }
        switchTo(0);
        syncRevealKey();

        // 焦点落到第一个键，遥控器立刻可用
        container.post(new Runnable() {
            @Override
            public void run() {
                if (!showing) return;
                View first = findFirstKey(pageLetters);
                if (first != null) first.requestFocus();
            }
        });
    }

    /** 收起键盘，焦点交还给输入框，系统 IME 能力恢复。 */
    public void hide() {
        if (!showing) return;
        showing = false;
        if (container != null) {
            container.setVisibility(View.GONE);
            if (container.getParent() instanceof ViewGroup) {
                ((ViewGroup) container.getParent()).removeView(container);
            }
        }
        if (formBox != null) {
            formBox.setDescendantFocusability(ViewGroup.FOCUS_BEFORE_DESCENDANTS);
            formBox.setTranslationY(0f);
        }
        if (target != null) {
            restoreSystemIme(target);
            final EditText t = target;
            t.post(new Runnable() {
                @Override
                public void run() {
                    if (!showing) t.requestFocus();
                }
            });
        }
        if (hiddenListener != null) hiddenListener.onHidden();
    }

    /** 登录页整体关闭时调用，释放对输入框的软键盘开关修改。 */
    public void release() {
        if (showing) hide();
        if (target != null) restoreSystemIme(target);
        target = null;
        container = null;
        pageLetters = null;
        pageSymbols = null;
        letterKeys.clear();
        caseKeys.clear();
    }

    /* ======================= 视图构建 ======================= */

    private void build() {
        Context ctx = activity;

        container = new FrameLayout(ctx);
        container.setBackgroundColor(0xF2141A22);

        FrameLayout shell = new FrameLayout(ctx);
        container.addView(shell, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        LinearLayout root = new LinearLayout(ctx);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(dp(10), dp(8), dp(10), dp(8));
        shell.addView(root, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        pageLetters = new LinearLayout(ctx);
        pageLetters.setOrientation(LinearLayout.VERTICAL);
        buildLetterPage(pageLetters);
        root.addView(pageLetters, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        pageSymbols = new LinearLayout(ctx);
        pageSymbols.setOrientation(LinearLayout.VERTICAL);
        buildSymbolPage(pageSymbols);
        root.addView(pageSymbols, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
    }

    private void buildLetterPage(LinearLayout page) {
        // 1) 数字行
        page.addView(row(page, new String[]{"1", "2", "3", "4", "5", "6", "7", "8", "9", "0"}, true));

        // 2) 字母 qwerty
        page.addView(row(page, new String[]{"q", "w", "e", "r", "t", "y", "u", "i", "o", "p"}, true));

        // 3) a~l + 退格
        LinearLayout r3 = newRow(page);
        for (String c : new String[]{"a", "s", "d", "f", "g", "h", "j", "k", "l"}) {
            r3.addView(letterKey(c));
        }
        r3.addView(actionKey("⌫", 1f, new Runnable() {
            @Override
            public void run() {
                backspace();
            }
        }));
        page.addView(r3);

        // 4) ⇧ + z~m + . -
        LinearLayout r4 = newRow(page);
        shiftKey = actionKey("⇧", 1f, new Runnable() {
            @Override
            public void run() {
                toggleShift();
            }
        });
        r4.addView(shiftKey);
        for (String c : new String[]{"z", "x", "c", "v", "b", "n", "m"}) {
            r4.addView(letterKey(c));
        }
        r4.addView(charKey(".", 1f));
        r4.addView(charKey("-", 1f));
        page.addView(r4);

        // 5) 空格 / 清空 / 符号 / 显示密码 / 完成
        LinearLayout r5 = newRow(page);
        r5.addView(actionKey("空格", 3f, new Runnable() {
            @Override
            public void run() {
                insert(" ");
            }
        }));
        r5.addView(actionKey("清空", 2f, new Runnable() {
            @Override
            public void run() {
                clearAll();
            }
        }));
        r5.addView(actionKey("符号", 2f, new Runnable() {
            @Override
            public void run() {
                switchTo(1);
                View first = findFirstKey(pageSymbols);
                if (first != null) first.requestFocus();
            }
        }));
        revealKey = actionKey("显示", 1f, new Runnable() {
            @Override
            public void run() {
                toggleReveal();
            }
        });
        r5.addView(revealKey);
        r5.addView(actionKey("完成", 2f, new Runnable() {
            @Override
            public void run() {
                hide();
            }
        }));
        page.addView(r5);
    }

    private void buildSymbolPage(LinearLayout page) {
        page.addView(row(page, new String[]{"!", "@", "#", "$", "%", "^", "&", "*", "(", ")"}, false));
        page.addView(row(page, new String[]{"-", "_", "=", "+", "[", "]", "{", "}", "|", "\\"}, false));
        page.addView(row(page, new String[]{";", ":", "'", "\"", ",", ".", "<", ">", "/", "?"}, false));

        LinearLayout r4 = newRow(page);
        r4.addView(charKey("`", 1f));
        r4.addView(charKey("~", 1f));
        r4.addView(charKey("€", 1f));
        r4.addView(actionKey("⌫", 1f, new Runnable() {
            @Override
            public void run() {
                backspace();
            }
        }));
        r4.addView(actionKey("空格", 2f, new Runnable() {
            @Override
            public void run() {
                insert(" ");
            }
        }));
        r4.addView(actionKey("字母", 3f, new Runnable() {
            @Override
            public void run() {
                switchTo(0);
                View first = findFirstKey(pageLetters);
                if (first != null) first.requestFocus();
            }
        }));
        r4.addView(actionKey("完成", 2f, new Runnable() {
            @Override
            public void run() {
                hide();
            }
        }));
        page.addView(r4);
    }

    private LinearLayout newRow(LinearLayout page) {
        LinearLayout row = new LinearLayout(activity);
        row.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(ROW_HEIGHT_DP));
        lp.topMargin = dp(GAP_DP);
        row.setLayoutParams(lp);
        return row;
    }

    private LinearLayout row(LinearLayout page, String[] chars, boolean letter) {
        LinearLayout row = newRow(page);
        for (String c : chars) row.addView(letter ? letterKey(c) : charKey(c, 1f));
        return row;
    }

    /** 字母键：小写存 tag，⇧ 切换时只改显示，输入时按当前状态取大小写。 */
    private TextView letterKey(String lower) {
        final TextView k = baseKey(lower, 1f, COLOR_KEY);
        k.setTag(lower);
        k.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                Object tag = v.getTag();
                if (tag == null) return;
                String c = String.valueOf(tag);
                insert(shifted ? c.toUpperCase() : c);
            }
        });
        letterKeys.add(k);
        caseKeys.add(k);
        return k;
    }

    private TextView charKey(String c, float weight) {
        final TextView k = baseKey(c, weight, COLOR_KEY);
        k.setTag(c);
        k.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                Object tag = v.getTag();
                if (tag != null) insert(String.valueOf(tag));
            }
        });
        return k;
    }

    private TextView actionKey(String label, float weight, final Runnable action) {
        final TextView k = baseKey(label, weight, COLOR_ACTION);
        k.setTag(null);
        k.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if (action != null) action.run();
            }
        });
        return k;
    }

    private TextView baseKey(String label, float weight, int color) {
        TextView k = new TextView(activity);
        k.setText(label);
        k.setGravity(Gravity.CENTER);
        k.setTextColor(0xFFFFFFFF);
        k.setTextSize(16);
        k.setFocusable(true);
        k.setClickable(true);
        k.setBackgroundDrawable(keyBackground(color));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.MATCH_PARENT, weight);
        lp.leftMargin = dp(GAP_DP);
        lp.rightMargin = dp(GAP_DP);
        k.setLayoutParams(lp);
        // 部分定制 ROM 的遥控器不把确认键分发给 TextView，这里显式接管一次
        k.setOnKeyListener(new View.OnKeyListener() {
            @Override
            public boolean onKey(View v, int keyCode, android.view.KeyEvent event) {
                if (event.getAction() != android.view.KeyEvent.ACTION_DOWN) return false;
                if (keyCode == android.view.KeyEvent.KEYCODE_DPAD_CENTER
                        || keyCode == android.view.KeyEvent.KEYCODE_ENTER
                        || keyCode == android.view.KeyEvent.KEYCODE_NUMPAD_ENTER
                        || keyCode == android.view.KeyEvent.KEYCODE_BUTTON_A
                        || keyCode == android.view.KeyEvent.KEYCODE_BUTTON_SELECT) {
                    v.performClick();
                    return true;
                }
                return false;
            }
        });
        return k;
    }

    private Drawable keyBackground(int normalColor) {
        StateListDrawable sl = new StateListDrawable();
        sl.addState(new int[]{android.R.attr.state_pressed}, roundRect(COLOR_KEY_PRESS));
        sl.addState(new int[]{android.R.attr.state_focused}, roundRect(COLOR_KEY_FOCUS));
        sl.addState(new int[]{}, roundRect(normalColor));
        return sl;
    }

    private GradientDrawable roundRect(int color) {
        GradientDrawable d = new GradientDrawable();
        d.setColor(color);
        d.setCornerRadius(dp(6));
        return d;
    }

    /* ======================= 输入逻辑 ======================= */

    private void insert(String text) {
        if (target == null || text == null) return;
        Editable ed = target.getText();
        if (ed == null) return;
        int start = target.getSelectionStart();
        int end = target.getSelectionEnd();
        if (start < 0) start = ed.length();
        if (end < start) end = start;
        ed.replace(start, end, text);
    }

    private void backspace() {
        if (target == null) return;
        Editable ed = target.getText();
        if (ed == null) return;
        int start = target.getSelectionStart();
        int end = target.getSelectionEnd();
        if (start != end) {
            ed.delete(Math.min(start, end), Math.max(start, end));
        } else if (start > 0) {
            ed.delete(start - 1, start);
        }
    }

    private void clearAll() {
        if (target == null) return;
        Editable ed = target.getText();
        if (ed != null) ed.clear();
    }

    private void toggleShift() {
        shifted = !shifted;
        for (TextView k : caseKeys) {
            Object tag = k.getTag();
            if (tag == null) continue;
            String c = String.valueOf(tag);
            k.setText(shifted ? c.toUpperCase() : c);
        }
        if (shiftKey != null) {
            shiftKey.setText(shifted ? "⇧ 大写" : "⇧ 小写");
            shiftKey.setBackgroundDrawable(keyBackground(shifted ? COLOR_PRIMARY : COLOR_ACTION));
        }
    }

    private void switchTo(int page) {
        if (pageLetters != null) pageLetters.setVisibility(page == 0 ? View.VISIBLE : View.GONE);
        if (pageSymbols != null) pageSymbols.setVisibility(page == 1 ? View.VISIBLE : View.GONE);
    }

    /** 密码框明文/密文切换：遥控器盲打最容易输错，给个开关。 */
    private void toggleReveal() {
        if (target == null) return;
        boolean secret = target.getTransformationMethod() instanceof PasswordTransformationMethod;
        if (secret) {
            target.setTransformationMethod(null);
            if (revealKey != null) revealKey.setText("隐藏");
        } else {
            target.setTransformationMethod(PasswordTransformationMethod.getInstance());
            if (revealKey != null) revealKey.setText("显示");
        }
    }

    private View findFirstKey(LinearLayout page) {
        if (page == null) return null;
        for (int i = 0; i < page.getChildCount(); i++) {
            View row = page.getChildAt(i);
            if (row instanceof ViewGroup && ((ViewGroup) row).getChildCount() > 0) {
                return ((ViewGroup) row).getChildAt(0);
            }
        }
        return null;
    }

    /**
     * 密码框才允许切换明文，其它输入框把这个键置灰（不隐藏，避免整行宽度跳变）。
     * 用 inputType 判断是否密码框：明文切换只改 transformation，不改 inputType，
     * 所以重开键盘后依然能认出它是密码框，按键文案跟随当前实际状态。
     */
    private void syncRevealKey() {
        if (revealKey == null) return;
        boolean isPwd = false;
        boolean plain = false;
        if (target != null) {
            int t = target.getInputType();
            isPwd = (t & android.text.InputType.TYPE_MASK_CLASS) == android.text.InputType.TYPE_CLASS_TEXT
                    && (t & android.text.InputType.TYPE_MASK_VARIATION)
                            == android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD;
            plain = isPwd && !(target.getTransformationMethod()
                    instanceof PasswordTransformationMethod);
        }
        revealKey.setVisibility(View.VISIBLE);
        revealKey.setEnabled(isPwd);
        revealKey.setFocusable(isPwd);
        revealKey.setAlpha(isPwd ? 1f : 0.35f);
        revealKey.setText(isPwd ? (plain ? "隐藏" : "显示") : "—");
    }

    private void hideSystemIme(EditText input) {
        try {
            InputMethodManager imm = (InputMethodManager) activity.getSystemService(Context.INPUT_METHOD_SERVICE);
            if (imm != null && input.getWindowToken() != null) {
                imm.hideSoftInputFromWindow(input.getWindowToken(), 0);
            }
            if (Build.VERSION.SDK_INT >= 21) input.setShowSoftInputOnFocus(false);
        } catch (Throwable ignored) {
        }
    }

    private void restoreSystemIme(EditText input) {
        try {
            if (Build.VERSION.SDK_INT >= 21) input.setShowSoftInputOnFocus(true);
        } catch (Throwable ignored) {
        }
    }

    /* ======================= 尺寸 ======================= */

    private int dp(int v) {
        return (int) (v * activity.getResources().getDisplayMetrics().density + 0.5f);
    }

    private int keyboardHeightPx() {
        return dp(PAD_DP * 2 + ROWS * ROW_HEIGHT_DP + ROWS * GAP_DP);
    }

    private int panelWidthPx() {
        int screen = activity.getResources().getDisplayMetrics().widthPixels - dp(24);
        int max = dp(MAX_WIDTH_DP);
        return Math.max(dp(280), Math.min(screen, max));
    }
}
