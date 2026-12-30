package org.telegram.messenger;

import android.content.SharedPreferences;
import android.util.Base64;

import androidx.annotation.Nullable;

import org.json.JSONArray;
import org.json.JSONObject;
import org.telegram.tgnet.ConnectionsManager;
import org.telegram.tgnet.TLRPC;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;

/**
 * Keeps a copy of the themes outside of the app: they are only on this device, and go away with the app or with the account.
 * {@link FeedController} tells what is in the copy and takes it back, {@link FeedBackupStorage} is where it is kept.
 */
public class FeedBackup extends BaseController {

    private static final String KEY_AUTO = "backup_auto";
    private static final String KEY_TIME = "backup_time";
    private static final String KEY_HASH = "backup_hash";

    private static final int VERSION = 1;
    private static final int PERIOD = 24 * 60 * 60;
    private static final int FIRST_CHECK_DELAY = 15_000;
    private static final int CHECK_PERIOD = 30 * 60 * 1000;
    private static final int MAX_FILE_SIZE = 64 * 1024 * 1024;
    private static final int CHANNELS_LIMIT = 100;

    /** A copy that was loaded and read. */
    public static class Content {
        final FeedBackupStorage.Copy copy;
        final JSONObject json;
        public final int date;
        public final int themesCount;

        Content(FeedBackupStorage.Copy copy, JSONObject json) throws Exception {
            this.copy = copy;
            this.json = json;
            date = json.getInt("time");
            themesCount = FeedController.getThemesCount(json);
        }
    }

    private final FeedController controller;
    private final FeedBackupStorage storage;
    private boolean saving;
    private int session;
    private int restoreId;

    FeedBackup(FeedController controller, int num) {
        super(num);
        this.controller = controller;
        storage = new FeedBackupSavedMessages(controller, num);
    }

    private SharedPreferences getPreferences() {
        return controller.getPreferences();
    }

    /** Logout. */
    void clear() {
        session++;
        saving = false;
    }

    // saving

    public boolean isAutomatic() {
        return getPreferences().getBoolean(KEY_AUTO, true);
    }

    public void setAutomatic(boolean automatic) {
        getPreferences().edit().putBoolean(KEY_AUTO, automatic).apply();
        if (automatic) {
            startChecking();
        }
    }

    /** 0 if there were none. */
    public int getLastTime() {
        return getPreferences().getInt(KEY_TIME, 0);
    }

    private final Runnable checkRunnable = this::check;

    void startChecking() {
        AndroidUtilities.cancelRunOnUIThread(checkRunnable);
        AndroidUtilities.runOnUIThread(checkRunnable, FIRST_CHECK_DELAY);
    }

    void stopChecking() {
        AndroidUtilities.cancelRunOnUIThread(checkRunnable);
    }

    /** Once a day, if something has changed. Without themes there is nothing to save, and the last copy must stay. */
    private void check() {
        AndroidUtilities.cancelRunOnUIThread(checkRunnable);
        AndroidUtilities.runOnUIThread(checkRunnable, CHECK_PERIOD);
        if (!isAutomatic() || saving || UserConfig.selectedAccount != currentAccount || !getUserConfig().isClientActivated() || controller.getOwnFolders().isEmpty() ||
                getConnectionsManager().getConnectionState() != ConnectionsManager.ConnectionStateConnected ||
                Math.abs(getConnectionsManager().getCurrentTime() - getLastTime()) < PERIOD) {
            return;
        }
        try {
            if (getHash(controller.exportThemes()).equals(getPreferences().getString(KEY_HASH, null))) {
                return;
            }
        } catch (Exception e) {
            FileLog.e(e);
            return;
        }
        save(null);
    }

    private static String getHash(JSONObject json) {
        return Utilities.MD5(json.toString());
    }

    public void save(@Nullable Utilities.Callback<Boolean> done) {
        final Utilities.Callback<Boolean> onDone = done != null ? done : success -> {};
        if (saving) {
            onDone.run(false);
            return;
        }
        final JSONObject json;
        final String hash;
        final int time = getConnectionsManager().getCurrentTime();
        final int themesCount = controller.getOwnFolders().size();
        final HashMap<Integer, File> photos = new HashMap<>();
        try {
            json = controller.exportThemes();
            hash = getHash(json);
            // what changes by itself is not compared
            json.put("version", VERSION);
            json.put("time", time);
            json.put("peers", controller.exportChannels());
            for (MessagesController.DialogFilter folder : controller.getOwnFolders()) {
                final File photo = controller.getFolderPhoto(folder.id);
                if (photo != null) {
                    photos.put(folder.id, photo);
                }
            }
        } catch (Exception e) {
            FileLog.e(e);
            onDone.run(false);
            return;
        }
        saving = true;
        final int saveSession = session;
        Utilities.globalQueue.postRunnable(() -> {
            File file = null;
            try {
                final JSONObject images = new JSONObject();
                for (HashMap.Entry<Integer, File> entry : photos.entrySet()) {
                    if (entry.getValue().exists()) {
                        images.put(Integer.toString(entry.getKey()), Base64.encodeToString(read(entry.getValue()), Base64.NO_WRAP));
                    }
                }
                json.put("photos", images);
                file = new File(AndroidUtilities.getCacheDir(), "feed_backup_" + currentAccount + "_" + System.currentTimeMillis() + ".json");
                try (OutputStream stream = new FileOutputStream(file)) {
                    stream.write(json.toString().getBytes(StandardCharsets.UTF_8));
                }
            } catch (Exception e) {
                FileLog.e(e);
                if (file != null) {
                    file.delete();
                    file = null;
                }
            }
            final File result = file;
            AndroidUtilities.runOnUIThread(() -> {
                if (saveSession != session || result == null) {
                    if (result != null) {
                        result.delete();
                    } else if (saveSession == session) {
                        saving = false;
                    }
                    onDone.run(false);
                    return;
                }
                storage.save(result, themesCount, success -> {
                    result.delete();
                    if (saveSession != session) {
                        return;
                    }
                    saving = false;
                    if (success) {
                        getPreferences().edit().putInt(KEY_TIME, time).putString(KEY_HASH, hash).apply();
                    }
                    onDone.run(success);
                });
            });
        });
    }

    private static byte[] read(File file) throws Exception {
        if (file.length() > MAX_FILE_SIZE) {
            throw new Exception("the file is too big");
        }
        final ByteArrayOutputStream result = new ByteArrayOutputStream((int) file.length());
        try (InputStream stream = new FileInputStream(file)) {
            final byte[] buffer = new byte[16 * 1024];
            int count;
            while ((count = stream.read(buffer)) > 0) {
                result.write(buffer, 0, count);
            }
        }
        return result.toByteArray();
    }

    // loading

    public void list(Utilities.Callback<ArrayList<FeedBackupStorage.Copy>> done) {
        storage.list(done);
    }

    /** Null if the copy could not be loaded or read. */
    public void load(FeedBackupStorage.Copy copy, Utilities.Callback<Content> done) {
        storage.load(copy, file -> {
            if (file == null) {
                done.run(null);
                return;
            }
            Utilities.globalQueue.postRunnable(() -> {
                Content content = null;
                try {
                    final JSONObject json = new JSONObject(new String(read(file), StandardCharsets.UTF_8));
                    if (json.getInt("version") == VERSION) {
                        content = new Content(copy, json);
                    }
                } catch (Exception e) {
                    FileLog.e(e);
                }
                final Content result = content;
                AndroidUtilities.runOnUIThread(() -> done.run(result));
            });
        });
    }

    /**
     * @param replace the themes of the copy take the place of the present ones, otherwise they are added to them
     * @param done the number of the channels that are left out, as the user is not subscribed to them; -1 if nothing was changed
     */
    public void restore(Content content, boolean replace, Utilities.Callback<Integer> done) {
        final int restoreSession = session;
        final int currentRestore = ++restoreId;
        final ArrayList<TLRPC.InputChannel> toRequest = new ArrayList<>();
        try {
            final JSONArray peers = content.json.getJSONArray("peers");
            for (int i = 0; i < peers.length(); i++) {
                final JSONObject peer = peers.getJSONObject(i);
                final long chatId = -peer.getLong("id");
                final TLRPC.Chat chat = getMessagesController().getChat(chatId);
                if (chat == null || chat.min) {
                    final TLRPC.TL_inputChannel channel = new TLRPC.TL_inputChannel();
                    channel.channel_id = chatId;
                    channel.access_hash = peer.getLong("hash");
                    toRequest.add(channel);
                }
            }
        } catch (Exception e) {
            FileLog.e(e);
            done.run(-1);
            return;
        }
        // on a new device the chat list is not loaded yet, and may not know the channels
        requestChannels(toRequest, success -> {
            if (!success || restoreSession != session || currentRestore != restoreId) {
                done.run(-1);
                return;
            }
            final Integer skipped = controller.importThemes(content.json, replace);
            if (skipped == null) {
                done.run(-1);
                return;
            }
            storage.onUsed(content.copy);
            if (replace) {
                // the copy is not made anew until the user changes something: it may know channels that were left out
                try {
                    getPreferences().edit().putInt(KEY_TIME, content.date).putString(KEY_HASH, getHash(controller.exportThemes())).apply();
                } catch (Exception e) {
                    FileLog.e(e);
                }
            }
            done.run(skipped);
        });
    }

    /** The user does not wait for {@link #restore} anymore. */
    public void cancelRestore() {
        restoreId++;
    }

    private void requestChannels(ArrayList<TLRPC.InputChannel> channels, Utilities.Callback<Boolean> done) {
        if (channels.isEmpty()) {
            done.run(true);
            return;
        }
        final ArrayList<TLRPC.InputChannel> part = new ArrayList<>(channels.subList(0, Math.min(CHANNELS_LIMIT, channels.size())));
        final ArrayList<TLRPC.InputChannel> rest = new ArrayList<>(channels.subList(part.size(), channels.size()));
        requestPart(part, success -> {
            if (success) {
                requestChannels(rest, done);
            } else {
                done.run(false);
            }
        });
    }

    /** One channel that is not available anymore makes the whole request fail: then it is looked for by halves. */
    private void requestPart(ArrayList<TLRPC.InputChannel> part, Utilities.Callback<Boolean> done) {
        final TLRPC.TL_channels_getChannels req = new TLRPC.TL_channels_getChannels();
        req.id.addAll(part);
        getConnectionsManager().sendRequest(req, (response, error) -> AndroidUtilities.runOnUIThread(() -> {
            if (response instanceof TLRPC.messages_Chats) {
                final ArrayList<TLRPC.Chat> chats = ((TLRPC.messages_Chats) response).chats;
                getMessagesStorage().putUsersAndChats(null, chats, true, true);
                getMessagesController().putChats(chats, false);
                done.run(true);
            } else if (error == null || error.code < 400 || error.code >= 420) {
                done.run(false);
            } else if (part.size() == 1) {
                done.run(true); // it is left out
            } else {
                final int half = part.size() / 2;
                requestPart(new ArrayList<>(part.subList(0, half)), success -> {
                    if (success) {
                        requestPart(new ArrayList<>(part.subList(half, part.size())), done);
                    } else {
                        done.run(false);
                    }
                });
            }
        }));
    }

    /** The channels of the copy that the user is subscribed to. */
    HashSet<Long> getAvailable(JSONArray peers) throws Exception {
        final HashSet<Long> result = new HashSet<>();
        for (int i = 0; i < peers.length(); i++) {
            final long dialogId = peers.getJSONObject(i).getLong("id");
            if (controller.canAdd(dialogId)) {
                result.add(dialogId);
            }
        }
        return result;
    }
}
