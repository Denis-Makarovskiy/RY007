package org.ry007.agent.ui;

import android.app.Activity;
import android.content.Context;
import android.graphics.Color;
import android.graphics.Typeface;
import android.view.Gravity;
import android.view.View;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

/** Мелкие помощники для экранов, собираемых кодом (без XML и R). Крупный шрифт и высокий контраст. */
final class UiKit {
    private UiKit() {}

    static int dp(Context c, int v) {
        return Math.round(v * c.getResources().getDisplayMetrics().density);
    }

    static LinearLayout column(Context c) {
        LinearLayout l = new LinearLayout(c);
        l.setOrientation(LinearLayout.VERTICAL);
        int p = dp(c, 20);
        l.setPadding(p, p, p, p);
        return l;
    }

    static ScrollView scroll(Activity a, LinearLayout content) {
        ScrollView s = new ScrollView(a);
        s.setFillViewport(true);
        s.setBackgroundColor(Color.WHITE);
        s.addView(content);
        return s;
    }

    static TextView title(Context c, String text) {
        TextView t = text(c, text, 24, true);
        t.setPadding(0, 0, 0, dp(c, 12));
        return t;
    }

    static TextView text(Context c, String text, int sp, boolean bold) {
        TextView t = new TextView(c);
        t.setText(text);
        t.setTextSize(sp);
        t.setTextColor(Color.rgb(20, 20, 20));
        if (bold) t.setTypeface(Typeface.DEFAULT_BOLD);
        t.setPadding(0, dp(c, 4), 0, dp(c, 4));
        return t;
    }

    static TextView warning(Context c, String text) {
        TextView t = text(c, text, 16, false);
        t.setTextColor(Color.rgb(150, 60, 0));
        return t;
    }

    static Button button(Context c, String label, View.OnClickListener l) {
        Button b = new Button(c);
        b.setText(label);
        b.setAllCaps(false);
        b.setTextSize(18);
        b.setOnClickListener(l);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(c, 8);
        b.setLayoutParams(lp);
        return b;
    }

    static EditText input(Context c, String hint, boolean multiline) {
        EditText e = new EditText(c);
        e.setHint(hint);
        e.setTextSize(18);
        e.setSingleLine(!multiline);
        e.setTextColor(Color.BLACK);
        e.setHintTextColor(Color.GRAY);
        return e;
    }

    static View spacer(Context c, int h) {
        View v = new View(c);
        v.setLayoutParams(new LinearLayout.LayoutParams(1, dp(c, h)));
        return v;
    }

    static void center(LinearLayout l) {
        l.setGravity(Gravity.CENTER_HORIZONTAL);
    }

    static String when(long serverMs) {
        return new java.text.SimpleDateFormat("d MMM, HH:mm", java.util.Locale.getDefault()).format(new java.util.Date(serverMs));
    }
}
