package org.telegram.ui;

import static org.telegram.messenger.LocaleController.formatString;
import static org.telegram.messenger.LocaleController.getString;

import org.telegram.messenger.FeedBackup;
import org.telegram.messenger.FeedController;
import org.telegram.messenger.LocaleController;
import org.telegram.messenger.R;
import org.telegram.messenger.time.FastDateFormat;
import org.telegram.ui.ActionBar.AlertDialog;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.Components.BulletinFactory;

/** Takes the data of the feed back from its last copy, see {@link FeedBackup}. */
class FeedDataRestorer {

    private final BaseFragment fragment;
    private final FeedBackup backup;
    private AlertDialog progressDialog;

    FeedDataRestorer(BaseFragment fragment) {
        this.fragment = fragment;
        backup = FeedController.getInstance(fragment.getCurrentAccount()).getBackup();
    }

    /** "31 Dec 2026 at 10:53" */
    static String formatDate(int date) {
        final LocaleController locale = LocaleController.getInstance();
        return formatString(R.string.FeedBackupDate, FastDateFormat.getInstance("d MMM yyyy", locale.getCurrentLocale()).format(date * 1000L), locale.getFormatterDay().format(date * 1000L));
    }

    static String formatThemes(int count) {
        final int last = count % 10;
        final boolean teen = count % 100 >= 11 && count % 100 <= 14;
        return formatString(last == 1 && !teen ? R.string.FeedThemesOne : last >= 2 && last <= 4 && !teen ? R.string.FeedThemesFew : R.string.FeedThemesMany, count);
    }

    /** The user has pressed the button. */
    void start() {
        if (fragment.getParentActivity() == null || progressDialog != null) {
            return;
        }
        final AlertDialog.Builder builder = new AlertDialog.Builder(fragment.getParentActivity(), fragment.getResourceProvider());
        builder.setTitle(getString(R.string.FeedBackupRestore));
        builder.setMessage(formatString(R.string.FeedBackupRestoreAlert, formatDate(backup.getLastTime())));
        builder.setPositiveButton(getString(R.string.FeedBackupRestoreButton), (dialog, which) -> restore());
        builder.setNegativeButton(getString(R.string.Cancel), null);
        fragment.showDialog(builder.create());
    }

    /** A copy was found after the installation. */
    void ask() {
        if (fragment.getParentActivity() == null || progressDialog != null || fragment.getVisibleDialog() != null || !backup.needAsk()) {
            return;
        }
        final AlertDialog.Builder builder = new AlertDialog.Builder(fragment.getParentActivity(), fragment.getResourceProvider());
        builder.setTitle(getString(R.string.FeedBackupRestore));
        builder.setMessage(formatString(R.string.FeedBackupFound, formatDate(backup.getLastTime()), formatThemes(Math.max(0, backup.getLastThemesCount()))));
        builder.setPositiveButton(getString(R.string.FeedBackupRestoreButton), (dialog, which) -> restore());
        builder.setNegativeButton(getString(R.string.FeedBackupDecline), (dialog, which) -> backup.decline());
        fragment.showDialog(builder.create());
    }

    private void restore() {
        if (fragment.getParentActivity() == null) {
            return;
        }
        final AlertDialog dialog = new AlertDialog(fragment.getParentActivity(), AlertDialog.ALERT_TYPE_SPINNER, fragment.getResourceProvider());
        final boolean[] cancelled = new boolean[1];
        dialog.setOnCancelListener(d -> {
            cancelled[0] = true;
            progressDialog = null;
            backup.cancelRestore();
        });
        dialog.showDelayed(300);
        progressDialog = dialog;
        backup.loadLast((content, found) -> {
            if (cancelled[0]) {
                return;
            }
            if (content == null) {
                finish(dialog, false, getString(found != null && !found ? R.string.FeedBackupNotFound : R.string.FeedBackupLoadFailed));
                return;
            }
            backup.restore(content, skipped -> {
                if (cancelled[0]) {
                    return;
                }
                if (skipped < 0) {
                    finish(dialog, false, getString(R.string.FeedBackupLoadFailed));
                } else {
                    finish(dialog, true, skipped > 0 ? formatString(R.string.FeedBackupLoadedWithout, skipped) : getString(R.string.FeedBackupLoaded));
                }
            });
        });
    }

    private void finish(AlertDialog dialog, boolean success, CharSequence text) {
        dialog.dismiss();
        progressDialog = null;
        if (fragment.getParentActivity() != null && fragment.getFragmentView() != null) {
            BulletinFactory.of(fragment).createSimpleBulletin(success ? R.raw.contact_check : R.raw.error, text, 3).show();
        }
    }
}
