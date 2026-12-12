package local.bilimp4.app;

import android.content.ActivityNotFoundException;
import android.content.Intent;
import android.net.Uri;
import android.view.Gravity;
import android.view.View;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import com.google.android.material.button.MaterialButton;
import com.google.android.material.card.MaterialCardView;
import com.google.android.material.dialog.MaterialAlertDialogBuilder;


final class AboutPanel {
    private static final String REPOSITORY = "https://github.com/JHR-deve/BiliView";
    private final MainActivity activity;
    private final LinearLayout page;
    private final TextView updateStatus;
    private final MaterialButton checkUpdate;
    private final MaterialButton showUpdate;
    private final MaterialButton installUpdate;
    private final TextView releaseNotes;
    private boolean detailsExpanded;
    private String detailsVersion;

    AboutPanel(MainActivity activity) {
        this.activity = activity;
        page = activity.column();
        MaterialCardView hero = new MaterialCardView(activity);
        hero.setCardElevation(0);
        hero.setStrokeWidth(0);
        hero.setRadius(activity.dp(24));
        hero.setCardBackgroundColor(activity.color(com.google.android.material.R.attr.colorSecondaryContainer));
        LinearLayout row = new LinearLayout(activity);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(activity.dp(18), activity.dp(18), activity.dp(18), activity.dp(18));
        ImageView icon = new ImageView(activity);
        icon.setImageResource(R.drawable.ic_launcher);
        row.addView(icon, new LinearLayout.LayoutParams(activity.dp(58), activity.dp(58)));
        LinearLayout labels = activity.column();
        var name = activity.text(activity.getString(R.string.app_name), 26, false);
        var version = activity.text(activity.getString(R.string.about_version, BuildConfig.VERSION_NAME,
                BuildConfig.VERSION_CODE), 14, true);
        int foreground = activity.color(com.google.android.material.R.attr.colorOnSecondaryContainer);
        name.setTextColor(foreground);
        version.setTextColor(foreground);
        labels.addView(name);
        labels.addView(version, activity.spacing(2));
        LinearLayout.LayoutParams size = new LinearLayout.LayoutParams(0, -2, 1);
        size.setMarginStart(activity.dp(16));
        row.addView(labels, size);
        hero.addView(row);
        page.addView(hero);

        page.addView(activity.text(activity.getString(R.string.about_update_title), 19, false), activity.spacing(20));
        checkUpdate = activity.button(activity.getString(R.string.about_update_check),
                com.google.android.material.R.attr.materialButtonStyle);
        checkUpdate.setOnClickListener(view -> activity.checkForUpdate());
        page.addView(checkUpdate, activity.spacing(8));
        updateStatus = activity.text("", 14, true);
        updateStatus.setVisibility(View.GONE);
        page.addView(updateStatus, activity.spacing(6));
        installUpdate = activity.button(activity.getString(R.string.about_update_install),
                com.google.android.material.R.attr.materialButtonStyle);
        installUpdate.setVisibility(View.GONE);
        page.addView(installUpdate, activity.spacing(6));
        showUpdate = activity.button(activity.getString(R.string.about_update_details),
                com.google.android.material.R.attr.materialButtonOutlinedStyle);
        showUpdate.setVisibility(View.GONE);
        showUpdate.setOnClickListener(view -> {
            detailsExpanded = !detailsExpanded;
            syncDetailsVisibility();
        });
        page.addView(showUpdate, activity.spacing(6));
        releaseNotes = activity.text("", 14, true);
        releaseNotes.setVisibility(View.GONE);
        page.addView(releaseNotes, activity.spacing(6));
        addLink(R.string.about_update_releases, AppUpdate.PAGE);
        MaterialButton changes = activity.button(activity.getString(R.string.about_changes_title),
                androidx.appcompat.R.attr.borderlessButtonStyle);
        changes.setOnClickListener(view -> new MaterialAlertDialogBuilder(activity)
                .setTitle(activity.getString(R.string.about_changes_version, BuildConfig.VERSION_NAME))
                .setMessage(R.string.about_changes_current)
                .setPositiveButton(android.R.string.ok, null)
                .show());
        page.addView(changes);

        section(activity, page, R.string.about_project_title, R.string.about_project);
        section(activity, page, R.string.about_access_title, R.string.about_access);
        addLink(R.string.shizuku_guide_title, "https://shizuku.rikka.app/zh-hans/guide/setup/");
        section(activity, page, R.string.about_source_title, R.string.about_source);
        addLink(R.string.about_github, REPOSITORY);
        addLink(R.string.about_license, REPOSITORY + "/blob/main/LICENSE");
    }

    LinearLayout view() {
        return page;
    }

    void renderUpdate(UpdateCheck check) {
        AppUpdate.Release release = check.release();
        checkUpdate.setEnabled(!check.manualChecking());
        showUpdate.setVisibility(release != null ? View.VISIBLE : View.GONE);
        String version = release == null ? null : release.version();
        if (!java.util.Objects.equals(detailsVersion, version)) {
            detailsVersion = version;
            detailsExpanded = false;
        }
        if (release != null) {
            String notes = release.notes();
            if (notes.length() > 1500) notes = notes.substring(0, 1500).trim() + "…";
            notes = notes.replaceAll("(?m)^#{1,6}\\s+", "")
                    .replaceAll("(?m)^- ", "• ").replace("`", "").trim();
            releaseNotes.setText(notes.isEmpty()
                    ? activity.getString(R.string.about_update_notes_unavailable) : notes);
        }
        syncDetailsVisibility();
        installUpdate.setVisibility(release != null ? View.VISIBLE : View.GONE);
        if (release != null) {
            installUpdate.setEnabled(!check.installationPending() && !check.manualChecking());
            installUpdate.setText(release.hasApk() ? R.string.about_update_install : R.string.about_update_releases);
            installUpdate.setOnClickListener(view -> {
                check.handled();
                if (release.hasApk()) activity.startUpdateDownload(release);
                else openLink(release.page());
            });
        } else {
            installUpdate.setOnClickListener(null);
        }
        if (check.manualChecking()) {
            updateStatus.setText(R.string.about_update_checking);
        } else if (release != null) {
            updateStatus.setText(activity.getString(R.string.about_update_found, release.version()));
        } else if (check.manualResult()) {
            updateStatus.setText(check.failed() ? R.string.about_update_unavailable
                    : R.string.about_update_current);
        } else {
            updateStatus.setVisibility(View.GONE);
            return;
        }
        updateStatus.setVisibility(View.VISIBLE);
    }

    private void syncDetailsVisibility() {
        showUpdate.setText(detailsExpanded ? R.string.about_update_details_hide : R.string.about_update_details);
        releaseNotes.setVisibility(detailsExpanded && detailsVersion != null ? View.VISIBLE : View.GONE);
    }

    private static void section(MainActivity activity, LinearLayout page, int title, int description) {
        page.addView(activity.text(activity.getString(title), 19, false), activity.spacing(20));
        page.addView(activity.text(activity.getString(description), 14, true), activity.spacing(6));
    }

    private void addLink(int label, String url) {
        MaterialButton link = activity.button(activity.getString(label),
                com.google.android.material.R.attr.materialButtonOutlinedStyle);
        link.setOnClickListener(view -> openLink(url));
        page.addView(link, activity.spacing(8));
    }

    private void openLink(String url) {
        try {
            activity.startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(url)));
        } catch (ActivityNotFoundException error) {
            Toast.makeText(activity, "没有可打开链接的浏览器", Toast.LENGTH_SHORT).show();
        }
    }

}
