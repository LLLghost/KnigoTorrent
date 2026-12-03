package ru.knigotor;

import android.content.Context;
import android.content.res.ColorStateList;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.ColorFilter;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.PixelFormat;
import android.graphics.Rect;
import android.graphics.Typeface;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.os.Build;
import android.text.SpannableString;
import android.text.Spanned;
import android.text.TextUtils;
import android.text.style.DynamicDrawableSpan;
import android.text.style.ImageSpan;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.AbsListView;
import android.widget.BaseAdapter;
import android.widget.Button;
import android.widget.ImageButton;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.TextView;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.function.Consumer;
import java.util.function.Function;

final class SourcesScreen extends LinearLayout {
    private static final int SOURCE_ROW = 0;
    private static final int EMPTY_ROW = 1;

    private final Appearance appearance;
    private final ListView list;
    private final Button retryButton;
    private final Rows rows = new Rows();

    SourcesScreen(Context context, Appearance appearance, Runnable back, Runnable add, Runnable retry,
                  Consumer<SourceRegistry.Source> open) {
        super(context);
        this.appearance = appearance;
        setOrientation(VERTICAL);
        setBackgroundColor(appearance.background);
        setPadding(dp(20), 0, dp(20), 0);

        LinearLayout header = new LinearLayout(context);
        header.setGravity(Gravity.CENTER_VERTICAL);
        header.setMinimumHeight(dp(68));
        addView(header, new LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT));

        ImageButton backButton = new ImageButton(context);
        backButton.setContentDescription(UiLanguage.text(R.string.source_back));
        backButton.setScaleType(ImageView.ScaleType.CENTER);
        backButton.setImageDrawable(new Icon(Mark.BACK, appearance.accent));
        backButton.setBackground(ripple(Color.TRANSPARENT, appearance.ripple, 24));
        backButton.setOnClickListener(view -> back.run());
        header.addView(backButton, new LayoutParams(dp(48), dp(48)));

        TextView title = text(UiLanguage.text(R.string.source_heading), 25, appearance.ink);
        title.setTypeface(Appearance.serif());
        if (Build.VERSION.SDK_INT >= 28) title.setAccessibilityHeading(true);
        LayoutParams titleParams = new LayoutParams(0, LayoutParams.WRAP_CONTENT, 1);
        titleParams.setMarginStart(dp(1));
        header.addView(title, titleParams);

        retryButton = button(UiLanguage.text(R.string.source_retry), 13, appearance.accent, Color.TRANSPARENT, appearance.ripple);
        retryButton.setContentDescription(UiLanguage.text(R.string.source_retry_index));
        retryButton.setVisibility(View.GONE);
        retryButton.setOnClickListener(view -> retry.run());
        LayoutParams retryParams = new LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT);
        retryParams.setMarginStart(dp(5));
        header.addView(retryButton, retryParams);

        list = new ListView(context);
        list.setDivider(null);
        list.setPadding(0, dp(8), 0, dp(20));
        list.setClipToPadding(false);
        list.setSelector(ripple(Color.TRANSPARENT, appearance.ripple, 12));
        list.setVerticalScrollBarEnabled(false);
        list.setItemsCanFocus(true);
        list.addFooterView(addFooter(add), null, false);
        list.setAdapter(rows);
        list.setOnItemClickListener((parent, view, position, id) -> {
            SourceRegistry.Source source = rows.getItem(position);
            if (source != null) open.accept(source);
        });
        addView(list, new LayoutParams(LayoutParams.MATCH_PARENT, 0, 1));
    }

    void update(List<SourceRegistry.Source> sources, Function<SourceRegistry.Source, String> describe,
                boolean canRetry) {
        int first = list.getFirstVisiblePosition();
        SourceRegistry.Source anchor = rows.getItem(first);
        View firstView = list.getChildAt(0);
        int offset = firstView == null ? 0 : firstView.getTop() - list.getPaddingTop();
        int newPosition = -1;
        if (anchor != null) {
            for (int index = 0; index < sources.size(); index++) {
                if (anchor.id.equals(sources.get(index).id)) {
                    newPosition = index;
                    break;
                }
            }
        }
        rows.replace(sources, describe);
        if (newPosition >= 0 && newPosition != first) list.setSelectionFromTop(newPosition, offset);
        retryButton.setVisibility(canRetry ? View.VISIBLE : View.GONE);
    }

    private View addFooter(Runnable add) {
        LinearLayout footer = new LinearLayout(getContext());
        footer.setOrientation(VERTICAL);
        footer.setPadding(0, dp(22), 0, 0);
        footer.setLayoutParams(new AbsListView.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        String action = UiLanguage.text(R.string.source_add);
        Button button = button(action, 16, appearance.buttonInk, appearance.accent, appearance.buttonRipple);
        SpannableString withIcon = new SpannableString("  " + action);
        Icon plus = new Icon(Mark.ADD, appearance.buttonInk);
        plus.setBounds(0, 0, dp(19), dp(19));
        withIcon.setSpan(new ImageSpan(plus, DynamicDrawableSpan.ALIGN_BASELINE), 0, 1,
                Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        button.setText(withIcon);
        button.setContentDescription(action);
        button.setMinimumHeight(dp(50));
        button.setOnClickListener(view -> add.run());
        footer.addView(button, new LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT));
        return footer;
    }

    private TextView text(String value, int size, int color) {
        TextView result = new TextView(getContext());
        result.setText(value);
        result.setTextSize(size);
        result.setTextColor(color);
        result.setIncludeFontPadding(false);
        return result;
    }

    private Button button(String value, int size, int color, int fill, int pressed) {
        Button result = new Button(getContext(), null, android.R.attr.borderlessButtonStyle);
        result.setText(value);
        result.setTextSize(size);
        result.setTextColor(color);
        result.setAllCaps(false);
        result.setGravity(Gravity.CENTER);
        result.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        result.setMinWidth(0);
        result.setMinimumHeight(dp(48));
        result.setPadding(dp(12), dp(10), dp(12), dp(10));
        result.setBackground(ripple(fill, pressed, 19));
        result.setStateListAnimator(null);
        return result;
    }

    private Drawable ripple(int fill, int pressed, int radius) {
        GradientDrawable mask = new GradientDrawable();
        mask.setColor(Color.WHITE);
        mask.setCornerRadius(dp(radius));
        GradientDrawable background = new GradientDrawable();
        background.setColor(fill);
        background.setCornerRadius(dp(radius));
        return new RippleDrawable(ColorStateList.valueOf(pressed),
                fill == Color.TRANSPARENT ? null : background, mask);
    }

    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }

    private final class Rows extends BaseAdapter {
        private List<SourceRegistry.Source> entries = Collections.emptyList();
        private Function<SourceRegistry.Source, String> describe = source -> "";

        void replace(List<SourceRegistry.Source> sources, Function<SourceRegistry.Source, String> status) {
            this.entries = new ArrayList<>(sources);
            this.describe = status;
            notifyDataSetChanged();
        }

        @Override public int getCount() {
            return Math.max(1, entries.size());
        }

        @Override public SourceRegistry.Source getItem(int position) {
            return position >= 0 && position < entries.size() ? entries.get(position) : null;
        }

        @Override public long getItemId(int position) {
            SourceRegistry.Source item = getItem(position);
            if (item == null) return Long.MIN_VALUE;
            long hash = 1125899906842597L;
            for (int index = 0; index < item.id.length(); index++) {
                hash = 31 * hash + item.id.charAt(index);
            }
            return hash;
        }

        @Override public boolean hasStableIds() {
            return true;
        }

        @Override public boolean areAllItemsEnabled() {
            return false;
        }

        @Override public boolean isEnabled(int position) {
            return getItem(position) != null;
        }

        @Override public int getViewTypeCount() {
            return 2;
        }

        @Override public int getItemViewType(int position) {
            return entries.isEmpty() ? EMPTY_ROW : SOURCE_ROW;
        }

        @Override public View getView(int position, View recycled, ViewGroup parent) {
            SourceRegistry.Source item = getItem(position);
            if (item == null) {
                if (recycled instanceof TextView) return recycled;
                TextView empty = text(UiLanguage.text(R.string.source_empty), 14, appearance.muted);
                empty.setPadding(dp(3), dp(12), dp(3), dp(8));
                return empty;
            }
            SourceRow row = recycled instanceof SourceRow ? (SourceRow) recycled : new SourceRow();
            row.bind(item, describe.apply(item));
            return row;
        }
    }

    private final class SourceRow extends LinearLayout {
        final TextView name;
        final TextView status;

        SourceRow() {
            super(SourcesScreen.this.getContext());
            setOrientation(VERTICAL);

            LinearLayout content = new LinearLayout(getContext());
            content.setGravity(Gravity.CENTER_VERTICAL);
            content.setMinimumHeight(dp(61));
            content.setPadding(dp(3), dp(12), dp(4), dp(12));
            addView(content, new LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT));

            LinearLayout labels = new LinearLayout(getContext());
            labels.setOrientation(VERTICAL);
            labels.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS);
            content.addView(labels, new LayoutParams(0, LayoutParams.WRAP_CONTENT, 1));

            name = text("", 16, appearance.ink);
            name.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
            name.setMaxLines(2);
            name.setEllipsize(TextUtils.TruncateAt.END);
            labels.addView(name, new LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT));

            status = text("", 12, appearance.muted);
            status.setMaxLines(3);
            status.setEllipsize(TextUtils.TruncateAt.END);
            status.setLineSpacing(dp(2), 1);
            LayoutParams statusParams = new LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT);
            statusParams.topMargin = dp(5);
            labels.addView(status, statusParams);

            ImageView next = new ImageView(getContext());
            next.setImageDrawable(new Icon(Mark.NEXT, appearance.ink));
            next.setScaleType(ImageView.ScaleType.CENTER);
            next.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
            LayoutParams nextParams = new LayoutParams(dp(24), dp(24));
            nextParams.setMarginStart(dp(10));
            content.addView(next, nextParams);

            View divider = new View(getContext());
            divider.setBackgroundColor(appearance.surfaceOutline);
            divider.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
            addView(divider, new LayoutParams(LayoutParams.MATCH_PARENT, dp(1)));
        }

        void bind(SourceRegistry.Source source, String description) {
            String type = source.opds() ? "OPDS" : source.parts.isEmpty() && source.magnets.isEmpty()
                    && !source.localIndices.isEmpty() ? "INPX" : UiLanguage.text(R.string.source_torrent);
            String detail = TextUtils.isEmpty(description) || type.equalsIgnoreCase(description)
                    ? type : type + " · " + description;
            name.setText(source.name);
            status.setText(detail);
            setContentDescription(source.name + ", " + detail);
        }
    }

    private enum Mark { BACK, NEXT, ADD }

    private final class Icon extends Drawable {
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Path strokes = new Path();

        Icon(Mark mark, int color) {
            paint.setColor(color);
            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeCap(Paint.Cap.ROUND);
            paint.setStrokeJoin(Paint.Join.ROUND);
            paint.setStrokeWidth(1.8f);
            switch (mark) {
                case BACK:
                    strokes.moveTo(20, 12);
                    strokes.lineTo(5, 12);
                    strokes.moveTo(12, 5);
                    strokes.lineTo(5, 12);
                    strokes.lineTo(12, 19);
                    break;
                case NEXT:
                    strokes.moveTo(9, 6);
                    strokes.lineTo(15, 12);
                    strokes.lineTo(9, 18);
                    break;
                case ADD:
                    strokes.moveTo(12, 4);
                    strokes.lineTo(12, 20);
                    strokes.moveTo(4, 12);
                    strokes.lineTo(20, 12);
                    break;
            }
        }

        @Override public void draw(Canvas canvas) {
            Rect bounds = getBounds();
            int restore = canvas.save();
            canvas.translate(bounds.left, bounds.top);
            canvas.scale(bounds.width() / 24f, bounds.height() / 24f);
            canvas.drawPath(strokes, paint);
            canvas.restoreToCount(restore);
        }

        @Override public void setAlpha(int alpha) {
            paint.setAlpha(alpha);
            invalidateSelf();
        }

        @Override public void setColorFilter(ColorFilter filter) {
            paint.setColorFilter(filter);
            invalidateSelf();
        }

        @Override public int getIntrinsicWidth() {
            return dp(22);
        }

        @Override public int getIntrinsicHeight() {
            return dp(22);
        }

        @Override public int getOpacity() {
            return PixelFormat.TRANSLUCENT;
        }
    }
}
