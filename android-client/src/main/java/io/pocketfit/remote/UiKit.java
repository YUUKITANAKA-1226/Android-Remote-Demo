package io.pocketfit.remote;

import android.app.AlertDialog;
import android.content.Context;
import android.content.res.ColorStateList;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.StateListDrawable;
import android.view.Gravity;
import android.view.View;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.RadioButton;
import android.widget.RadioGroup;
import android.widget.ScrollView;
import android.widget.SeekBar;
import android.widget.Switch;
import android.widget.TextView;

import java.text.Normalizer;

final class UiKit {
    static final int BG = 0xff111820;
    static final int PANEL = 0xff1c2732;
    static final int TEXT = 0xffeff4f9;
    static final int MUTED = 0xff9fb0c2;
    static final int ACCENT = 0xff82e3c2;

    private final Context context;

    UiKit(Context context) {
        this.context = context;
    }

    Context context() { return context; }

    static String normalized(EditText field) {
        return Normalizer.normalize(field.getText(), Normalizer.Form.NFKC);
    }

    int dp(int value) {
        return Math.round(value * context.getResources().getDisplayMetrics().density);
    }

    LinearLayout panel(LinearLayout parent, String heading) {
        var view = column();
        view.setPadding(dp(14), dp(12), dp(14), dp(12));
        var layout = new LinearLayout.LayoutParams(-1, -2);
        layout.topMargin = dp(16);
        view.setBackground(background(PANEL, 15));
        parent.addView(view, layout);
        var text = label(heading, 19, TEXT);
        text.setTypeface(Typeface.DEFAULT_BOLD);
        view.addView(text);
        return view;
    }

    LinearLayout column() {
        var result = new LinearLayout(context);
        result.setOrientation(LinearLayout.VERTICAL);
        return result;
    }

    LinearLayout actions(LinearLayout parent) {
        var row = new LinearLayout(context);
        row.setGravity(Gravity.CENTER_VERTICAL);
        parent.addView(row);
        return row;
    }

    LinearLayout dialogPanel() {
        var view = column();
        view.setPadding(dp(20), dp(10), dp(20), dp(14));
        return view;
    }

    ScrollView scroll(LinearLayout panel) {
        var view = new ScrollView(context);
        view.addView(panel);
        return view;
    }

    AlertDialog.Builder menuDialog() {
        return new AlertDialog.Builder(context) {
            @Override public AlertDialog create() {
                var dialog = super.create();
                final ControllerMenuNavigation[] navHolder = new ControllerMenuNavigation[1];
                dialog.setOnShowListener(ignored -> {
                    var window = dialog.getWindow();
                    if (window == null) return;
                    var decor = window.getDecorView();
                    var navigation = new ControllerMenuNavigation(decor, dialog::dispatchKeyEvent);
                    navHolder[0] = navigation;
                    decor.setOnGenericMotionListener((view, event) -> navigation.handle(event));
                });
                dialog.setOnDismissListener(ignored -> {
                    if (navHolder[0] != null) navHolder[0].cancel();
                });
                return dialog;
            }
        };
    }

    RadioButton addRoute(RadioGroup group, String name) {
        var option = new RadioButton(context);
        option.setId(View.generateViewId());
        option.setText(name);
        option.setMinHeight(dp(48));
        group.addView(option, new RadioGroup.LayoutParams(0, -2, 1));
        return option;
    }

    RadioGroup radioChoices(LinearLayout panel, int saved, int[] values, String[] labels) {
        var group = new RadioGroup(context);
        group.setOrientation(RadioGroup.HORIZONTAL);
        int checkedId = View.NO_ID, fallbackId = View.NO_ID;
        for (int i = 0; i < values.length; i++) {
            var button = addRoute(group, labels[i]);
            button.setTag(values[i]);
            if (values[i] == saved) checkedId = button.getId();
            if (fallbackId == View.NO_ID) fallbackId = button.getId();
        }
        group.check(checkedId == View.NO_ID ? fallbackId : checkedId);
        panel.addView(group);
        return group;
    }

    static int selectedRadioValue(RadioGroup group, int defaultValue) {
        var selected = group.findViewById(group.getCheckedRadioButtonId());
        return selected != null && selected.getTag() instanceof Integer value ? value : defaultValue;
    }

    static void selectRadioValue(RadioGroup group, int value) {
        for (int i = 0; i < group.getChildCount(); i++) {
            var child = group.getChildAt(i);
            if (child.getTag() instanceof Integer tag && tag == value) {
                group.check(child.getId());
                return;
            }
        }
    }

    TextView label(String text, int size, int color) {
        var view = new TextView(context);
        view.setText(text);
        view.setTextSize(size);
        view.setTextColor(color);
        return view;
    }

    TextView sectionHeading(LinearLayout parent, String text, int topMarginDp) {
        var heading = label(text, 14, TEXT);
        var params = new LinearLayout.LayoutParams(-1, -2);
        params.topMargin = dp(topMarginDp);
        parent.addView(heading, params);
        return heading;
    }

    EditText field(LinearLayout parent, String hint, String value, int type) {
        var view = new EditText(context);
        view.setSingleLine(true);
        view.setInputType(type);
        view.setTextSize(15);
        view.setText(value);
        view.setHint(hint);
        view.setContentDescription(hint);
        view.setTextColor(TEXT);
        view.setHintTextColor(MUTED);
        view.setBackgroundTintList(ColorStateList.valueOf(0xff526375));
        parent.addView(view, new LinearLayout.LayoutParams(-1, dp(48)));
        return view;
    }

    Button toolbarButton(LinearLayout parent, String text, Runnable click) {
        var button = new Button(context);
        button.setText(text);
        button.setTextSize(11);
        button.setAllCaps(false);
        button.setTextColor(TEXT);
        button.setBackgroundTintList(ColorStateList.valueOf(0xff334353));
        button.setMinimumWidth(dp(44));
        button.setMinimumHeight(dp(36));
        button.setPadding(dp(8), dp(2), dp(8), dp(2));
        button.setOnClickListener(v -> click.run());
        var params = new LinearLayout.LayoutParams(-2, dp(36));
        params.leftMargin = dp(4);
        parent.addView(button, params);
        return button;
    }

    Button action(LinearLayout parent, String text, Runnable click, boolean primary) {
        var button = new Button(context);
        button.setText(text);
        button.setTextSize(13);
        button.setAllCaps(false);
        button.setTextColor(primary ? BG : TEXT);
        button.setBackground(focusableBackground(primary ? ACCENT : 0xff334353, primary ? 0xffffffff : ACCENT, 10));
        button.setPadding(dp(10), dp(6), dp(10), dp(6));
        button.setOnClickListener(v -> click.run());
        var layout = new LinearLayout.LayoutParams(parent.getOrientation() == LinearLayout.HORIZONTAL ? 0 : -1, dp(48), 1);
        layout.rightMargin = dp(6);
        layout.topMargin = dp(4);
        layout.bottomMargin = dp(4);
        parent.addView(button, layout);
        return button;
    }

    StateListDrawable focusableBackground(int fillColor, int focusStrokeColor, int radius) {
        var focused = background(fillColor, radius);
        focused.setStroke(dp(3), focusStrokeColor);
        var pressed = background(fillColor & 0xccffffff, radius);
        var normal = background(fillColor, radius);
        var states = new StateListDrawable();
        states.addState(new int[] {android.R.attr.state_pressed}, pressed);
        states.addState(new int[] {android.R.attr.state_focused}, focused);
        states.addState(new int[0], normal);
        return states;
    }

    Switch toggle(LinearLayout layout, String text, boolean checked) {
        var control = new Switch(context);
        control.setText(text);
        control.setChecked(checked);
        control.setMinHeight(dp(48));
        layout.addView(control);
        return control;
    }

    SeekBar slider(LinearLayout layout, String title, int min, int max, int value) {
        return slider(layout, title, min, max, value, null);
    }

    SeekBar slider(LinearLayout layout, String title, int min, int max, int value, Runnable onChanged) {
        var text = label(title + " · " + value, 15, TEXT);
        layout.addView(text);
        var bar = new SeekBar(context);
        bar.setMin(min);
        bar.setMax(max);
        bar.setKeyProgressIncrement(1);
        bar.setProgress(value);
        bar.setContentDescription(title);
        bar.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override public void onProgressChanged(SeekBar view, int progress, boolean user) {
                text.setText(title + " · " + progress);
                if (onChanged != null) onChanged.run();
            }
            @Override public void onStartTrackingTouch(SeekBar view) { }
            @Override public void onStopTrackingTouch(SeekBar view) { }
        });
        layout.addView(bar, new LinearLayout.LayoutParams(-1, dp(42)));
        return bar;
    }

    GradientDrawable background(int color, int radius) {
        var shape = new GradientDrawable();
        shape.setColor(color);
        shape.setCornerRadius(dp(radius));
        return shape;
    }
}
