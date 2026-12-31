package com.hhhj.mailnode.android;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.drawable.GradientDrawable;
import android.view.Gravity;
import android.view.View;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.text.SimpleDateFormat;
import java.util.Date;

/** Programmatic-UI helpers (Telegram/Messenger-style light theme). */
final class Ui {
    private Ui() {}

    static final int ACCENT = 0xFF2481CC;
    static final int ACCENT_DARK = 0xFF1B6CAD;
    static final int BG = 0xFFF4F6F8;
    static final int CHAT_BG = 0xFFE3EAEF;
    static final int MINE_BUBBLE = 0xFFEEFFDE;
    static final int TEXT = 0xFF1A1A1A;
    static final int MUTED = 0xFF70798A;
    static final int BORDER = 0xFFDDE3E8;
    static final int GREEN = 0xFF2E7D32;
    static final int RED = 0xFFC0392B;
    static final int[] AVATAR_COLORS = {
            0xFFE17076, 0xFFEDA86C, 0xFFA695E7, 0xFF7BC862,
            0xFF6EC9CB, 0xFF65A5DD, 0xFFEE7AAE
    };

    static int dp(Context ctx, int value) {
        return Math.round(value * ctx.getResources().getDisplayMetrics().density);
    }

    static GradientDrawable rounded(int color, float radiusDp, Context ctx) {
        GradientDrawable d = new GradientDrawable();
        d.setColor(color);
        d.setCornerRadius(dp(ctx, (int) radiusDp));
        return d;
    }

    static GradientDrawable roundedStroke(int color, int strokeColor, float radiusDp, Context ctx) {
        GradientDrawable d = rounded(color, radiusDp, ctx);
        d.setStroke(Math.max(1, dp(ctx, 1)), strokeColor);
        return d;
    }

    static TextView text(Context ctx, String s, float sp, int color, boolean bold) {
        TextView t = new TextView(ctx);
        t.setText(s);
        t.setTextSize(sp);
        t.setTextColor(color);
        if (bold) t.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
        return t;
    }

    static EditText field(Context ctx, String hint, boolean password) {
        EditText e = new EditText(ctx);
        e.setHint(hint);
        e.setTextSize(16);
        e.setTextColor(TEXT);
        e.setHintTextColor(0xFF9AA5B1);
        e.setSingleLine(true);
        e.setBackground(roundedStroke(Color.WHITE, BORDER, 10, ctx));
        e.setPadding(dp(ctx, 14), dp(ctx, 12), dp(ctx, 14), dp(ctx, 12));
        if (password) {
            e.setInputType(android.text.InputType.TYPE_CLASS_TEXT
                    | android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD);
        }
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        e.setLayoutParams(lp);
        return e;
    }

    static Button primaryButton(Context ctx, String label) {
        Button b = new Button(ctx);
        b.setText(label);
        b.setTextSize(16);
        b.setTextColor(Color.WHITE);
        b.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
        b.setBackground(rounded(ACCENT, 12, ctx));
        b.setAllCaps(false);
        b.setMinHeight(dp(ctx, 52));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(ctx, 52));
        b.setLayoutParams(lp);
        return b;
    }

    static Button smallButton(Context ctx, String label) {
        Button b = new Button(ctx);
        b.setText(label);
        b.setTextSize(14);
        b.setTextColor(ACCENT_DARK);
        b.setBackground(rounded(0xFFEEF3F7, 10, ctx));
        b.setAllCaps(false);
        b.setMinHeight(dp(ctx, 44));
        b.setPadding(dp(ctx, 14), dp(ctx, 8), dp(ctx, 14), dp(ctx, 8));
        return b;
    }

    static LinearLayout column(Context ctx) {
        LinearLayout l = new LinearLayout(ctx);
        l.setOrientation(LinearLayout.VERTICAL);
        return l;
    }

    static LinearLayout row(Context ctx) {
        LinearLayout l = new LinearLayout(ctx);
        l.setOrientation(LinearLayout.HORIZONTAL);
        l.setGravity(Gravity.CENTER_VERTICAL);
        return l;
    }

    static View spacer(Context ctx, int heightDp) {
        View v = new View(ctx);
        v.setLayoutParams(new LinearLayout.LayoutParams(1, dp(ctx, heightDp)));
        return v;
    }

    static LinearLayout.LayoutParams matchWrap() {
        return new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
    }

    static LinearLayout card(Context ctx) {
        LinearLayout l = column(ctx);
        l.setBackground(rounded(Color.WHITE, 16, ctx));
        l.setPadding(dp(ctx, 16), dp(ctx, 14), dp(ctx, 16), dp(ctx, 14));
        l.setLayoutParams(matchWrap());
        return l;
    }

    static EditText input(Context ctx, String hint) {
        return field(ctx, hint, false);
    }

    static AvatarView avatar(Context ctx, String name, String email, int sizeDp) {
        return new AvatarView(ctx, name, sizeDp);
    }

    static LinearLayout.LayoutParams matchWeight() {
        return new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f);
    }

    static LinearLayout.LayoutParams weight(float w) {
        return new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, w);
    }

    static String formatTime(long ts) {
        Date d = new Date(ts);
        SimpleDateFormat day = new SimpleDateFormat("yyyy-MM-dd");
        if (day.format(d).equals(day.format(new Date()))) {
            return new SimpleDateFormat("HH:mm").format(d);
        }
        return new SimpleDateFormat("MM-dd HH:mm").format(d);
    }

    static int avatarColor(String name) {
        int h = name == null ? 0 : Math.abs(name.hashCode());
        return AVATAR_COLORS[h % AVATAR_COLORS.length];
    }

    static class AvatarView extends View {
        private final String initial;
        private final int color;
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint textPaint = new Paint(Paint.ANTI_ALIAS_FLAG);

        AvatarView(Context ctx, String name, int sizeDp) {
            super(ctx);
            String n = name == null || name.trim().length() == 0 ? "?" : name.trim();
            this.initial = n.substring(0, 1).toUpperCase();
            this.color = avatarColor(n);
            int size = dp(ctx, sizeDp);
            setLayoutParams(new LinearLayout.LayoutParams(size, size));
            textPaint.setColor(Color.WHITE);
            textPaint.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
            textPaint.setTextAlign(Paint.Align.CENTER);
            textPaint.setTextSize(size * 0.42f);
        }

        @Override
        protected void onDraw(Canvas canvas) {
            super.onDraw(canvas);
            paint.setColor(color);
            float r = Math.min(getWidth(), getHeight()) / 2f;
            canvas.drawCircle(getWidth() / 2f, getHeight() / 2f, r, paint);
            Paint.FontMetrics fm = textPaint.getFontMetrics();
            float y = getHeight() / 2f - (fm.ascent + fm.descent) / 2f;
            canvas.drawText(initial, getWidth() / 2f, y, textPaint);
        }
    }
}
