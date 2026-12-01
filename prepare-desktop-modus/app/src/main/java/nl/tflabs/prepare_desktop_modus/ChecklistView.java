// SPDX-License-Identifier: Apache-2.0
package nl.tflabs.prepare_desktop_modus;

import android.content.Context;
import android.content.res.ColorStateList;
import android.util.AttributeSet;
import android.view.LayoutInflater;
import android.view.View;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.TextView;

import java.util.ArrayList;
import java.util.List;

/**
 * Checklist rows (layout/item_check.xml): icon, title, status chip. The icon is an empty circle
 * while waiting, a spinner while running, then a coloured status icon. Tapping a row shows its
 * details and explanation; rows that are not OK open by themselves.
 */
public final class ChecklistView extends LinearLayout {

    /** Outcome of one step; decides icon and colours. */
    enum Kind {
        OK(R.drawable.ic_check_circle, R.color.ok, R.color.ok_container),
        FIXED(R.drawable.ic_check_circle, R.color.info, R.color.info_container),
        TODO(R.drawable.ic_error, R.color.warn, R.color.warn_container),
        REBOOT(R.drawable.ic_restart, R.color.reboot, R.color.reboot_container),
        WAIT(R.drawable.ic_schedule, R.color.warn, R.color.warn_container),
        FAIL(R.drawable.ic_cancel, R.color.fail, R.color.fail_container),
        SKIPPED(R.drawable.ic_skipped, R.color.neutral_status, R.color.neutral_container);

        final int icon;
        final int color;
        final int container;

        Kind(int icon, int color, int container) {
            this.icon = icon;
            this.color = color;
            this.container = container;
        }
    }

    private enum RowState { PENDING, RUNNING, DONE }

    private final class Row {
        final View root;
        final ImageView icon;
        final ProgressBar spinner;
        final TextView title;
        final TextView status;
        final ImageView chevron;
        final View more;
        final TextView detail;
        final TextView purpose;
        RowState state = RowState.PENDING;

        Row(String text, boolean firstInSection) {
            if (!firstInSection) {
                View divider = new View(getContext());
                divider.setBackgroundColor(getContext().getColor(R.color.outline_variant));
                LayoutParams lp = new LayoutParams(LayoutParams.MATCH_PARENT, 1);
                lp.setMarginStart(dp(60));
                addView(divider, lp);
            }
            root = LayoutInflater.from(getContext()).inflate(R.layout.item_check, ChecklistView.this, false);
            icon = root.findViewById(R.id.icon);
            spinner = root.findViewById(R.id.spinner);
            title = root.findViewById(R.id.title);
            status = root.findViewById(R.id.status);
            chevron = root.findViewById(R.id.chevron);
            more = root.findViewById(R.id.more);
            detail = root.findViewById(R.id.detail);
            purpose = root.findViewById(R.id.purpose);
            title.setText(text);
            icon.setImageResource(R.drawable.ic_pending);
            icon.setImageTintList(ColorStateList.valueOf(getContext().getColor(R.color.outline_variant)));
            root.setOnClickListener(v -> {
                if (hasMore()) setOpen(more.getVisibility() != View.VISIBLE);
            });
            root.setClickable(false);
            addView(root);
        }

        boolean hasMore() {
            return detail.getVisibility() == View.VISIBLE || purpose.getVisibility() == View.VISIBLE;
        }

        void setOpen(boolean open) {
            more.setVisibility(open ? View.VISIBLE : View.GONE);
            chevron.animate().rotation(open ? 180 : 0).setDuration(150).start();
        }
    }

    private final List<Row> rows = new ArrayList<>();

    public ChecklistView(Context context) {
        this(context, null);
    }

    public ChecklistView(Context context, AttributeSet attrs) {
        super(context, attrs);
        setOrientation(VERTICAL);
    }

    /** Replaces the list with these steps, all waiting. */
    void setSteps(List<String> titles) {
        setSteps(titles, null);
    }

    /** @param sections section title per step, or null for one plain list */
    void setSteps(List<String> titles, List<String> sections) {
        removeAllViews();
        rows.clear();
        String current = null;
        for (int i = 0; i < titles.size(); i++) {
            String section = sections == null ? null : sections.get(i);
            boolean newSection = section != null && !section.equals(current);
            if (newSection) addSectionHeader(section, i == 0);
            current = section;
            rows.add(new Row(titles.get(i), i == 0 || newSection));
        }
    }

    private void addSectionHeader(String title, boolean first) {
        TextView t = new TextView(getContext());
        t.setText(title);
        t.setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 13);
        t.setTypeface(android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.NORMAL));
        t.setTextColor(getContext().getColor(R.color.primary));
        t.setPadding(dp(20), dp(first ? 10 : 22), dp(20), dp(4));
        addView(t);
    }

    boolean isEmpty() {
        return rows.isEmpty();
    }

    void running(int i) {
        Row r = row(i);
        if (r == null) return;
        r.state = RowState.RUNNING;
        r.icon.setVisibility(View.INVISIBLE);
        r.spinner.setVisibility(View.VISIBLE);
        r.title.setTextColor(getContext().getColor(R.color.on_surface));
    }

    /**
     * @param chip   short status shown in a coloured chip (null = no chip, used for plain OK)
     * @param detail what was found or done; shown when the row is opened
     * @param purpose plain-language explanation; shown when the row is opened
     */
    void done(int i, Kind kind, String chip, String detail, String purpose) {
        Row r = row(i);
        if (r == null) return;
        r.state = RowState.DONE;
        Context c = getContext();
        int color = c.getColor(kind.color);
        r.spinner.setVisibility(View.GONE);
        r.icon.setVisibility(View.VISIBLE);
        r.icon.setImageResource(kind.icon);
        r.icon.setImageTintList(ColorStateList.valueOf(color));
        r.title.setTextColor(c.getColor(kind == Kind.SKIPPED ? R.color.on_surface_variant : R.color.on_surface));

        if (chip != null) {
            r.status.setText(chip);
            r.status.setTextColor(color);
            r.status.setBackgroundTintList(ColorStateList.valueOf(c.getColor(kind.container)));
            r.status.setVisibility(View.VISIBLE);
        } else {
            r.status.setVisibility(View.GONE);
        }

        boolean hasDetail = detail != null && !detail.isEmpty();
        r.detail.setText(hasDetail ? detail : "");
        r.detail.setVisibility(hasDetail ? View.VISIBLE : View.GONE);
        boolean hasPurpose = purpose != null && !purpose.isEmpty();
        r.purpose.setText(hasPurpose ? purpose : "");
        r.purpose.setVisibility(hasPurpose ? View.VISIBLE : View.GONE);

        boolean expandable = r.hasMore();
        r.root.setClickable(expandable);
        r.chevron.setVisibility(expandable ? View.VISIBLE : View.INVISIBLE);
        r.setOpen(expandable && kind != Kind.OK && kind != Kind.SKIPPED);
    }

    /** After a job ended: a step still spinning failed, steps never started were skipped. */
    void closeOpen(String runningReason) {
        for (int i = 0; i < rows.size(); i++) {
            Row r = rows.get(i);
            if (r.state == RowState.RUNNING) done(i, Kind.FAIL, "Failed", runningReason, null);
            else if (r.state == RowState.PENDING) done(i, Kind.SKIPPED, "Skipped", null, null);
        }
    }

    private Row row(int i) {
        return i >= 0 && i < rows.size() ? rows.get(i) : null;
    }

    private int dp(int v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }
}
