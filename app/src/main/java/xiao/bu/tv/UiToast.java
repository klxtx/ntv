package xiao.bu.tv;

import android.app.Activity;
import android.content.Context;
import android.content.ContextWrapper;
import android.graphics.drawable.GradientDrawable;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.TextView;
import android.widget.Toast;

/**
 * 屏内提示条，用来替代系统 Toast。
 *
 * 为什么不用系统 Toast：部分电视/盒子（尤其国产 ROM）把 Holo 暗色主题覆写成
 * 亮色，系统 Toast 就变成"白底 + 白字"——用户完全看不见提示。Toast 的窗口
 * 由系统绘制，背景色与文字色都改不了，只能绕开：这里自己在 Activity 的内容
 * 区域加一条浮层，背景、文字、位置全部自己定。
 *
 * 外观：深色半透明圆角底 + 亮蓝色文字 + 细白描边。深色底保证白底/暗底系统
 * 都能看清，蓝字在白色系统上也依然可读（用户要求）。
 *
 * 用法与 Toast 一致：UiToast.show(ctx, "文案")，可在任意线程调用。
 */
public final class UiToast {

    /** 文字亮蓝：在深色底上清晰，在白色系统上也不至于看不见。 */
    private static final int TEXT_COLOR = 0xFF6FB3FF;
    private static final int BACK_COLOR = 0xF01A222C;
    private static final int STROKE_COLOR = 0x55FFFFFF;

    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static View currentView;
    private static Runnable pendingHide;

    private UiToast() {
    }

    public static void show(Context context, CharSequence text) {
        show(context, text, Toast.LENGTH_SHORT);
    }

    public static void show(Context context, int resId) {
        if (context == null) return;
        show(context, context.getText(resId), Toast.LENGTH_SHORT);
    }

    /** 与 Toast.makeText 同签名的兼容写法：调用点只需换类名，链式 .show() 照旧。 */
    public static Simple makeText(Context context, CharSequence text, int duration) {
        return new Simple(context, text, duration);
    }

    public static Simple makeText(Context context, int resId, int duration) {
        return new Simple(context, context == null ? "" : context.getText(resId), duration);
    }

    /** 立即收起当前提示条（对应 Toast.cancel）。 */
    public static void hide() {
        Runnable task = new Runnable() {
            @Override
            public void run() {
                if (pendingHide != null) {
                    MAIN.removeCallbacks(pendingHide);
                    pendingHide = null;
                }
                View view = currentView;
                currentView = null;
                if (view != null && view.getParent() instanceof ViewGroup) {
                    ((ViewGroup) view.getParent()).removeView(view);
                }
            }
        };
        if (Looper.myLooper() == Looper.getMainLooper()) task.run();
        else MAIN.post(task);
    }

    /** 轻量替身，只为兼容 `Toast.makeText(...).show()` 的写法。 */
    public static final class Simple {
        private final Context context;
        private final int duration;
        private CharSequence text;

        Simple(Context context, CharSequence text, int duration) {
            this.context = context;
            this.text = text;
            this.duration = duration;
        }

        public Simple setText(CharSequence value) {
            this.text = value;
            return this;
        }

        public void show() {
            UiToast.show(context, text, duration);
        }

        public void cancel() {
            UiToast.hide();
        }
    }

    /**
     * @param duration 用 Toast.LENGTH_SHORT / LENGTH_LONG，时长按同样语义换算
     */
    public static void show(Context context, CharSequence text, int duration) {
        if (context == null || text == null) return;
        final Activity activity = activityOf(context);
        final CharSequence message = text;
        final long millis = duration == Toast.LENGTH_LONG ? 3200L : 1900L;
        if (activity == null) {
            // 拿不到 Activity（极少见）：退回系统 Toast，至少不静默丢掉消息
            if (Looper.myLooper() == Looper.getMainLooper()) {
                Toast.makeText(context, message, duration).show();
            } else {
                MAIN.post(new Runnable() {
                    @Override
                    public void run() {
                        Toast.makeText(context.getApplicationContext(), message, duration).show();
                    }
                });
            }
            return;
        }
        Runnable task = new Runnable() {
            @Override
            public void run() {
                showOnUi(activity, message, millis);
            }
        };
        if (Looper.myLooper() == Looper.getMainLooper()) task.run();
        else MAIN.post(task);
    }

    /**
     * 提示条要浮在一切之上，所以优先挂到内容区域的 FrameLayout；
     * 个别机型/主题会把 content 换成别的容器，这时退回 decorView（一定是 FrameLayout）。
     */
    private static ViewGroup contentOf(Activity activity) {
        View found = activity.findViewById(android.R.id.content);
        if (found instanceof FrameLayout) return (FrameLayout) found;
        View decor = activity.getWindow() == null ? null : activity.getWindow().getDecorView();
        if (decor instanceof FrameLayout) return (FrameLayout) decor;
        return null;
    }

    private static Activity activityOf(Context context) {
        Context c = context;
        while (c instanceof ContextWrapper) {
            if (c instanceof Activity) return (Activity) c;
            Context base = ((ContextWrapper) c).getBaseContext();
            if (base == null || base == c) break;
            c = base;
        }
        return c instanceof Activity ? (Activity) c : null;
    }

    private static void showOnUi(Activity activity, CharSequence text, long millis) {
        if (activity.isFinishing()) return;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.JELLY_BEAN_MR1 && activity.isDestroyed()) return;
        ViewGroup container = contentOf(activity);
        if (container == null) return;

        // 上一次的提示还在：直接复用，换成新文案并重新计时（不叠加一堆浮层）
        if (currentView != null && currentView.getParent() == container) {
            TextView reuse = currentView instanceof TextView ? (TextView) currentView : null;
            if (reuse != null) {
                reuse.setText(text);
                restartHide(container, millis);
                return;
            }
            removeNow(container);
        } else if (currentView != null) {
            currentView = null;
        }

        float density = activity.getResources().getDisplayMetrics().density;
        TextView view = new TextView(activity);
        view.setText(text);
        view.setTextColor(TEXT_COLOR);
        view.setTextSize(15);
        view.setGravity(Gravity.CENTER);
        view.setPadding(Math.round(18 * density), Math.round(11 * density),
                Math.round(18 * density), Math.round(11 * density));
        view.setMaxLines(4);

        GradientDrawable background = new GradientDrawable();
        background.setColor(BACK_COLOR);
        background.setCornerRadius(22 * density);
        background.setStroke(Math.max(1, Math.round(density)), STROKE_COLOR);
        view.setBackground(background);

        // 提示条绝不参与焦点：遥控器焦点必须留在原控件上，否则登录页按确认会没反应
        view.setFocusable(false);
        view.setClickable(false);
        view.setFocusableInTouchMode(false);

        FrameLayout.LayoutParams params = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        params.gravity = Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL;
        params.bottomMargin = Math.round(96 * density);
        int side = Math.round(48 * density);
        params.leftMargin = side;
        params.rightMargin = side;

        view.setAlpha(0f);
        container.addView(view, params);
        view.bringToFront();
        view.animate().alpha(1f).setDuration(180).start();
        currentView = view;
        restartHide(container, millis);
    }

    private static void restartHide(final ViewGroup container, long millis) {
        if (pendingHide != null) MAIN.removeCallbacks(pendingHide);
        pendingHide = new Runnable() {
            @Override
            public void run() {
                final View view = currentView;
                currentView = null;
                if (view == null) return;
                view.animate().alpha(0f).setDuration(220).withEndAction(new Runnable() {
                    @Override
                    public void run() {
                        if (view.getParent() == container) container.removeView(view);
                    }
                }).start();
            }
        };
        MAIN.postDelayed(pendingHide, millis);
    }

    private static void removeNow(ViewGroup container) {
        View view = currentView;
        currentView = null;
        if (view != null && view.getParent() == container) container.removeView(view);
    }
}
