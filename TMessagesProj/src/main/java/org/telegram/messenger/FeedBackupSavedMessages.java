package org.telegram.messenger;

import org.telegram.tgnet.TLRPC;
import org.telegram.tgnet.tl.TL_update;

import java.io.File;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;

/** The copy of the themes is a file in Saved Messages. A newer one takes the place of the file in the same message. */
public class FeedBackupSavedMessages extends BaseController implements FeedBackupStorage {

    private static final String KEY_MESSAGE = "backup_message";
    private static final String FILE_NAME = "lenta_themes.json";
    private static final int SEARCH_LIMIT = 100;

    private final FeedController controller;

    FeedBackupSavedMessages(FeedController controller, int num) {
        super(num);
        this.controller = controller;
    }

    private int getMessageId() {
        return controller.getPreferences().getInt(KEY_MESSAGE, 0);
    }

    private void setMessageId(int id) {
        controller.getPreferences().edit().putInt(KEY_MESSAGE, id).apply();
    }

    private TLRPC.InputPeer getPeer() {
        return getMessagesController().getInputPeer(getUserConfig().getClientUserId());
    }

    @Override
    public void save(File file, int themesCount, Utilities.Callback<Boolean> done) {
        getFileLoader().uploadFile(file.getAbsolutePath(), inputFile -> {
            if (inputFile == null) {
                done.run(false);
                return;
            }
            final TLRPC.TL_inputMediaUploadedDocument media = new TLRPC.TL_inputMediaUploadedDocument();
            media.file = inputFile;
            media.force_file = true;
            media.mime_type = "application/json";
            final TLRPC.TL_documentAttributeFilename name = new TLRPC.TL_documentAttributeFilename();
            name.file_name = FILE_NAME;
            media.attributes.add(name);
            final String caption = LocaleController.formatString(R.string.FeedBackupCaption, themesCount);
            if (getMessageId() != 0) {
                edit(file, themesCount, media, caption, done);
            } else {
                send(media, caption, done);
            }
        });
    }

    private void edit(File file, int themesCount, TLRPC.InputMedia media, String caption, Utilities.Callback<Boolean> done) {
        final TLRPC.TL_messages_editMessage req = new TLRPC.TL_messages_editMessage();
        req.peer = getPeer();
        req.id = getMessageId();
        req.message = caption;
        req.flags |= 1 << 11;
        req.media = media;
        req.flags |= 1 << 14;
        getConnectionsManager().sendRequest(req, (response, error) -> {
            if (response instanceof TLRPC.Updates) {
                getMessagesController().processUpdates((TLRPC.Updates) response, false);
            }
            AndroidUtilities.runOnUIThread(() -> {
                if (error != null && error.code == 400 && !"MESSAGE_NOT_MODIFIED".equals(error.text)) {
                    setMessageId(0); // the user has deleted the message: a new one is sent
                    save(file, themesCount, done);
                } else {
                    done.run(error == null || error.code == 400);
                }
            });
        });
    }

    private void send(TLRPC.InputMedia media, String caption, Utilities.Callback<Boolean> done) {
        final TLRPC.TL_messages_sendMedia req = new TLRPC.TL_messages_sendMedia();
        req.peer = getPeer();
        req.media = media;
        req.message = caption;
        req.silent = true;
        req.random_id = Utilities.random.nextLong();
        getConnectionsManager().sendRequest(req, (response, error) -> {
            int id = 0;
            if (response instanceof TLRPC.Updates) {
                final TLRPC.Updates updates = (TLRPC.Updates) response;
                for (TLRPC.Update update : updates.updates) {
                    if (update instanceof TL_update.TL_updateMessageID && ((TL_update.TL_updateMessageID) update).random_id == req.random_id) {
                        id = ((TL_update.TL_updateMessageID) update).id;
                    }
                }
                getMessagesController().processUpdates(updates, false);
            }
            final int messageId = id;
            AndroidUtilities.runOnUIThread(() -> {
                if (error == null && messageId != 0) {
                    setMessageId(messageId);
                }
                done.run(error == null);
            });
        });
    }

    @Override
    public void list(Utilities.Callback<ArrayList<Copy>> done) {
        final ArrayList<Copy> copies = new ArrayList<>();
        final HashSet<Integer> ids = new HashSet<>();
        final int[] state = {2, 0};
        // by the name, and among the last files: the search may not know about a file yet
        for (String query : new String[]{FILE_NAME, ""}) {
            final TLRPC.TL_messages_search req = new TLRPC.TL_messages_search();
            req.peer = getPeer();
            req.q = query;
            req.filter = new TLRPC.TL_inputMessagesFilterDocument();
            req.limit = SEARCH_LIMIT;
            getConnectionsManager().sendRequest(req, (response, error) -> AndroidUtilities.runOnUIThread(() -> {
                if (response instanceof TLRPC.messages_Messages) {
                    state[1]++;
                    for (TLRPC.Message message : ((TLRPC.messages_Messages) response).messages) {
                        if (isCopy(message) && ids.add(message.id)) {
                            copies.add(new Copy(Math.max(message.date, message.edit_date), message));
                        }
                    }
                }
                if (--state[0] == 0) {
                    Collections.sort(copies, (a, b) -> Integer.compare(b.date, a.date));
                    done.run(state[1] == 0 ? null : copies);
                }
            }));
        }
    }

    private static boolean isCopy(TLRPC.Message message) {
        final TLRPC.Document document = MessageObject.getDocument(message);
        final String name = document != null ? FileLoader.getDocumentFileName(document) : null;
        return name != null && name.equals(FILE_NAME);
    }

    @Override
    public void load(Copy copy, Utilities.Callback<File> done) {
        final MessageObject message = new MessageObject(currentAccount, (TLRPC.Message) copy.source, false, false);
        final TLRPC.Document document = message.getDocument();
        final String name = FileLoader.getAttachFileName(document);
        final NotificationCenter.NotificationCenterDelegate[] observer = new NotificationCenter.NotificationCenterDelegate[1];
        observer[0] = (id, account, args) -> {
            if (!name.equals(args[0])) {
                return;
            }
            getNotificationCenter().removeObserver(observer[0], NotificationCenter.fileLoaded);
            getNotificationCenter().removeObserver(observer[0], NotificationCenter.fileLoadFailed);
            done.run(id == NotificationCenter.fileLoaded ? (File) args[1] : null);
        };
        final File file = getFileLoader().getPathToAttach(document, true);
        if (file.exists() && file.length() == document.size) {
            done.run(file);
            return;
        }
        getNotificationCenter().addObserver(observer[0], NotificationCenter.fileLoaded);
        getNotificationCenter().addObserver(observer[0], NotificationCenter.fileLoadFailed);
        getFileLoader().loadFile(document, message, FileLoader.PRIORITY_HIGH, 1);
    }

    @Override
    public void onUsed(Copy copy) {
        setMessageId(((TLRPC.Message) copy.source).id);
    }
}
