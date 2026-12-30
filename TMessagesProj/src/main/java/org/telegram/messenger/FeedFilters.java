package org.telegram.messenger;

import android.text.TextUtils;
import android.util.SparseArray;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.collection.LongSparseArray;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;
import org.telegram.tgnet.TLRPC;
import org.telegram.tgnet.tl.TL_keyboard;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.Iterator;
import java.util.Map;
import java.util.Locale;

/**
 * Which posts the feed hides. The rules are common for the whole feed, and a folder may have its own ones instead.
 * A filter that was turned on hides old posts too. When it is turned off, the posts it has hidden by then stay hidden:
 * its rules are kept ({@link Frozen}) for the posts up to that moment.
 */
public class FeedFilters {

    public static final int REPOSTS = 0;
    public static final int LINKS = 1;
    public static final int WORDS = 2;
    /** Only posts with media stay, see {@link Rule#media}. */
    public static final int MEDIA = 3;
    /** Posts with the author's buttons under them. */
    public static final int BUTTONS = 4;
    public static final int COUNT = 5;

    public static final int MEDIA_PHOTO = 1;
    public static final int MEDIA_VIDEO = 1 << 1;
    public static final int MEDIA_GIF = 1 << 2;
    public static final int MEDIA_VOICE = 1 << 3;
    public static final int MEDIA_ROUND = 1 << 4;
    public static final int MEDIA_MUSIC = 1 << 5;
    public static final int MEDIA_FILE = 1 << 6;
    public static final int MEDIA_STICKER = 1 << 7;
    public static final int MEDIA_POLL = 1 << 8;
    public static final int MEDIA_ALL = (1 << 9) - 1;

    /** The rules of the whole feed. */
    public static final int COMMON = 0;

    public static final int MAX_LINKS_LIMIT = 20;
    private static final int DEFAULT_MAX_LINKS = 3;
    private static final String[] DEFAULT_SITES = {"youtube.com", "youtu.be", "twitch.tv"};

    public static class Rule {
        public boolean enabled;
        /** The channels that the rule does not apply to. */
        public final ArrayList<Long> exceptions = new ArrayList<>();
        /** LINKS: a post with more links is hidden. */
        public int maxLinks = DEFAULT_MAX_LINKS;
        /** WORDS: the words and phrases. LINKS: the sites, links to which do not count. */
        public final ArrayList<String> list = new ArrayList<>();
        /** MEDIA: the kinds of media, posts with which are shown. */
        public int media = MEDIA_ALL;

        private Rule copy() {
            final Rule rule = new Rule();
            rule.enabled = enabled;
            rule.maxLinks = maxLinks;
            rule.media = media;
            rule.exceptions.addAll(exceptions);
            rule.list.addAll(list);
            return rule;
        }

        private JSONObject save() throws JSONException {
            final JSONObject object = new JSONObject();
            object.put("enabled", enabled);
            object.put("links", maxLinks);
            object.put("media", media);
            object.put("list", new JSONArray(list));
            object.put("exceptions", new JSONArray(exceptions));
            return object;
        }

        private static Rule load(JSONObject object) throws JSONException {
            final Rule rule = new Rule();
            rule.enabled = object.getBoolean("enabled");
            rule.maxLinks = object.getInt("links");
            rule.media = object.optInt("media", MEDIA_ALL);
            final JSONArray list = object.getJSONArray("list");
            for (int i = 0; i < list.length(); i++) {
                rule.list.add(list.getString(i));
            }
            final JSONArray exceptions = object.getJSONArray("exceptions");
            for (int i = 0; i < exceptions.length(); i++) {
                rule.exceptions.add(exceptions.getLong(i));
            }
            return rule;
        }

        private boolean isSame(Rule rule) {
            return maxLinks == rule.maxLinks && media == rule.media && list.equals(rule.list) && exceptions.equals(rule.exceptions);
        }
    }

    private static class Rules {
        final Rule[] rules = new Rule[COUNT];

        static Rules createDefault() {
            final Rules result = new Rules();
            for (int i = 0; i < COUNT; i++) {
                result.rules[i] = new Rule();
            }
            for (String site : DEFAULT_SITES) {
                result.rules[LINKS].list.add(site);
            }
            return result;
        }

        Rules copy() {
            final Rules result = new Rules();
            for (int i = 0; i < COUNT; i++) {
                result.rules[i] = rules[i].copy();
            }
            return result;
        }

        JSONArray save() throws JSONException {
            final JSONArray array = new JSONArray();
            for (int i = 0; i < COUNT; i++) {
                array.put(rules[i].save());
            }
            return array;
        }

        static Rules load(JSONArray array) throws JSONException {
            final Rules result = new Rules();
            for (int i = 0; i < COUNT; i++) {
                // saved before the filter was added
                result.rules[i] = i < array.length() ? Rule.load(array.getJSONObject(i)) : new Rule();
            }
            return result;
        }
    }

    /** A rule that was turned off. */
    private static class Frozen {
        final int type;
        final Rule rule;
        /** Channel's id to the id of its last post at that moment. */
        final LongSparseArray<Integer> until = new LongSparseArray<>();

        Frozen(int type, Rule rule) {
            this.type = type;
            this.rule = rule;
        }
    }

    private static class Folder {
        boolean own;
        /** Kept while the folder uses the common ones, to be there when it is switched back. */
        @Nullable
        Rules rules;
        final ArrayList<Frozen> frozen = new ArrayList<>();
        /** Albums with a hidden photo are hidden as a whole. */
        final HashSet<Long> hiddenGroups = new HashSet<>();
    }

    private final FeedController controller;
    private Rules common = Rules.createDefault();
    private final SparseArray<Folder> folders = new SparseArray<>();

    FeedFilters(FeedController controller) {
        this.controller = controller;
    }

    // settings

    @NonNull
    private Folder getFolder(int folderId) {
        Folder folder = folders.get(folderId);
        if (folder == null) {
            folders.put(folderId, folder = new Folder());
        }
        return folder;
    }

    private Rules getRules(int folderId) {
        final Folder folder = folderId != COMMON ? folders.get(folderId) : null;
        return folder != null && folder.own && folder.rules != null ? folder.rules : common;
    }

    public boolean hasOwnRules(int folderId) {
        final Folder folder = folders.get(folderId);
        return folder != null && folder.own;
    }

    /** To read only, see {@link #edit}. */
    public Rule getRule(int folderId, int type) {
        return getRules(folderId).rules[type];
    }

    public interface Editor {
        void edit(Rule rule);
    }

    public void edit(int folderId, int type, Editor editor) {
        change(() -> editor.edit(getRules(folderId).rules[type]));
    }

    public void setOwnRules(int folderId, boolean own) {
        change(() -> {
            final Folder folder = getFolder(folderId);
            if (own && folder.rules == null) {
                folder.rules = common.copy();
            }
            folder.own = own;
        });
    }

    private void change(Runnable change) {
        final ArrayList<MessagesController.DialogFilter> feedFolders = controller.getFolders();
        final ArrayList<Rules> before = new ArrayList<>();
        for (int i = 0; i < feedFolders.size(); i++) {
            before.add(getRules(feedFolders.get(i).id).copy());
        }
        change.run();
        for (int i = 0; i < feedFolders.size(); i++) {
            final Rules after = getRules(feedFolders.get(i).id);
            for (int type = 0; type < COUNT; type++) {
                if (before.get(i).rules[type].enabled && !after.rules[type].enabled) {
                    freeze(feedFolders.get(i), type, before.get(i).rules[type]);
                }
            }
        }
        for (int i = 0; i < folders.size(); i++) {
            folders.valueAt(i).hiddenGroups.clear();
        }
        controller.onFiltersChanged();
    }

    private void freeze(MessagesController.DialogFilter feedFolder, int type, Rule rule) {
        final Folder folder = getFolder(feedFolder.id);
        Frozen frozen = null;
        for (int i = 0; i < folder.frozen.size(); i++) {
            if (folder.frozen.get(i).type == type && folder.frozen.get(i).rule.isSame(rule)) {
                frozen = folder.frozen.get(i);
                break;
            }
        }
        if (frozen == null) {
            folder.frozen.add(frozen = new Frozen(type, rule));
        }
        for (long dialogId : feedFolder.alwaysShow) {
            if (!rule.exceptions.contains(dialogId)) {
                frozen.until.put(dialogId, Math.max(frozen.until.get(dialogId, 0), controller.getTopMessageId(dialogId)));
            }
        }
    }

    void removeFolder(int folderId) {
        folders.remove(folderId);
        controller.saveFilters();
    }

    void clear() {
        common = Rules.createDefault();
        folders.clear();
    }

    String save() {
        try {
            final JSONObject object = new JSONObject();
            object.put("common", common.save());
            final JSONArray array = new JSONArray();
            for (int i = 0; i < folders.size(); i++) {
                final Folder folder = folders.valueAt(i);
                final JSONObject folderObject = new JSONObject();
                folderObject.put("id", folders.keyAt(i));
                folderObject.put("own", folder.own);
                if (folder.rules != null) {
                    folderObject.put("rules", folder.rules.save());
                }
                final JSONArray frozenArray = new JSONArray();
                for (Frozen frozen : folder.frozen) {
                    final JSONObject frozenObject = new JSONObject();
                    frozenObject.put("type", frozen.type);
                    frozenObject.put("rule", frozen.rule.save());
                    final JSONObject until = new JSONObject();
                    for (int a = 0; a < frozen.until.size(); a++) {
                        until.put(Long.toString(frozen.until.keyAt(a)), frozen.until.valueAt(a));
                    }
                    frozenObject.put("until", until);
                    frozenArray.put(frozenObject);
                }
                folderObject.put("frozen", frozenArray);
                array.put(folderObject);
            }
            object.put("folders", array);
            return object.toString();
        } catch (JSONException e) {
            FileLog.e(e);
            return null;
        }
    }

    void load(@Nullable String json) {
        if (json == null) {
            return;
        }
        try {
            parse(new JSONObject(json), null);
        } catch (Exception e) {
            FileLog.e(e);
        }
    }

    /** @param ids to add the rules of these folders to the present ones: the id in json to the id of the folder here; the common rules stay */
    void parse(JSONObject object, @Nullable Map<Integer, Integer> ids) throws JSONException {
        final Rules newCommon = Rules.load(object.getJSONArray("common"));
        if (ids == null) {
            common = newCommon;
        }
        final JSONArray array = object.getJSONArray("folders");
        for (int i = 0; i < array.length(); i++) {
            final JSONObject folderObject = array.getJSONObject(i);
            final int savedId = folderObject.getInt("id");
            if (ids != null && !ids.containsKey(savedId)) {
                continue;
            }
            final Folder folder = getFolder(ids != null ? ids.get(savedId) : savedId);
            folder.frozen.clear();
            folder.own = folderObject.getBoolean("own");
            if (folderObject.has("rules")) {
                folder.rules = Rules.load(folderObject.getJSONArray("rules"));
            }
            final JSONArray frozenArray = folderObject.getJSONArray("frozen");
            for (int a = 0; a < frozenArray.length(); a++) {
                final JSONObject frozenObject = frozenArray.getJSONObject(a);
                final Frozen frozen = new Frozen(frozenObject.getInt("type"), Rule.load(frozenObject.getJSONObject("rule")));
                final JSONObject until = frozenObject.getJSONObject("until");
                final Iterator<String> keys = until.keys();
                while (keys.hasNext()) {
                    final String key = keys.next();
                    frozen.until.put(Long.parseLong(key), until.getInt(key));
                }
                folder.frozen.add(frozen);
            }
        }
    }

    // posts

    /** False if no post of the folder can be hidden. */
    boolean isActive(int folderId) {
        final Folder folder = folders.get(folderId);
        if (folder != null && !folder.frozen.isEmpty()) {
            return true;
        }
        for (Rule rule : getRules(folderId).rules) {
            if (rule.enabled) {
                return true;
            }
        }
        return false;
    }

    boolean isHidden(int folderId, MessageObject message) {
        if (!isActive(folderId)) {
            return false;
        }
        final Folder folder = getFolder(folderId);
        final long groupId = message.getGroupId();
        if (groupId != 0 && folder.hiddenGroups.contains(groupId)) {
            return true;
        }
        if (isHiddenByRules(folderId, folder, message, false)) {
            if (groupId != 0) {
                folder.hiddenGroups.add(groupId);
            }
            return true;
        }
        // the kind of media is of its own for every part of an album
        return isHiddenByRules(folderId, folder, message, true);
    }

    private boolean isHiddenByRules(int folderId, Folder folder, MessageObject message, boolean byMedia) {
        final Rules rules = getRules(folderId);
        for (int type = 0; type < COUNT; type++) {
            if ((type == MEDIA) == byMedia && rules.rules[type].enabled && hides(rules.rules[type], type, message)) {
                return true;
            }
        }
        for (int i = 0; i < folder.frozen.size(); i++) {
            final Frozen frozen = folder.frozen.get(i);
            if ((frozen.type == MEDIA) == byMedia && message.getId() <= frozen.until.get(message.getDialogId(), 0) && hides(frozen.rule, frozen.type, message)) {
                return true;
            }
        }
        return false;
    }

    private boolean hides(Rule rule, int type, MessageObject message) {
        if (rule.exceptions.contains(message.getDialogId())) {
            return false;
        }
        switch (type) {
            case REPOSTS:
                return isRepost(message);
            case LINKS:
                final ArrayList<String> sites = new ArrayList<>(rule.list);
                addChannelLinks(sites, message.getDialogId());
                final int count = countLinks(message, sites);
                return count > rule.maxLinks || count > 0 && isOnlyLinks(message);
            case MEDIA:
                return (getMediaKinds(message.messageOwner.media, message.getGroupId() != 0) & rule.media) == 0;
            case BUTTONS:
                return hasButtons(message);
            default:
                return !rule.list.isEmpty() && hasWord(message, rule.list);
        }
    }

    /** The kinds of media in the post, 0 if it has none. A preview of a link is not media. */
    private static int getMediaKinds(TLRPC.MessageMedia media, boolean inAlbum) {
        if (media instanceof TLRPC.TL_messageMediaUnsupported) {
            return MEDIA_ALL; // this version does not know what it is
        } else if (media instanceof TLRPC.TL_messageMediaPhoto) {
            return MEDIA_PHOTO;
        } else if (media instanceof TLRPC.TL_messageMediaPoll) {
            return MEDIA_POLL;
        } else if (media instanceof TLRPC.TL_messageMediaPaidMedia) {
            int kinds = 0;
            for (TLRPC.MessageExtendedMedia extended : media.extended_media) {
                if (extended instanceof TLRPC.TL_messageExtendedMedia) {
                    kinds |= getMediaKinds(((TLRPC.TL_messageExtendedMedia) extended).media, inAlbum);
                } else if (extended instanceof TLRPC.TL_messageExtendedMediaPreview) {
                    kinds |= (((TLRPC.TL_messageExtendedMediaPreview) extended).flags & 4) != 0 ? MEDIA_VIDEO : MEDIA_PHOTO;
                }
            }
            return kinds;
        } else if (media instanceof TLRPC.TL_messageMediaStory) {
            return media.storyItem != null && media.storyItem.media != null ? getMediaKinds(media.storyItem.media, false) : MEDIA_PHOTO | MEDIA_VIDEO;
        } else if (media instanceof TLRPC.TL_messageMediaDocument) {
            final TLRPC.Document document = media.document;
            if (document == null) {
                return MEDIA_ALL;
            } else if (MessageObject.isStickerDocument(document) || MessageObject.isVideoSticker(document) || MessageObject.isAnimatedStickerDocument(document, true)) {
                return MEDIA_STICKER;
            } else if (MessageObject.isRoundVideoDocument(document)) {
                return MEDIA_ROUND;
            } else if (MessageObject.isVoiceDocument(document)) {
                return MEDIA_VOICE;
            } else if (MessageObject.isGifDocument(document, inAlbum)) {
                return MEDIA_GIF;
            } else if (MessageObject.isVideoDocument(document)) {
                return MEDIA_VIDEO;
            } else if (MessageObject.isMusicDocument(document)) {
                return MEDIA_MUSIC;
            }
            return MEDIA_FILE;
        }
        return 0;
    }

    /** A post of another channel. */
    private static boolean isRepost(MessageObject message) {
        final TLRPC.MessageFwdHeader forward = message.messageOwner.fwd_from;
        return forward != null && forward.from_id instanceof TLRPC.TL_peerChannel && -forward.from_id.channel_id != message.getDialogId();
    }

    /** Reactions and comments are not buttons of the post. */
    private static boolean hasButtons(MessageObject message) {
        if (message.messageOwner.reply_markup instanceof TLRPC.TL_replyInlineMarkup) {
            for (TL_keyboard.KeyboardInlineButtonRow row : ((TLRPC.TL_replyInlineMarkup) message.messageOwner.reply_markup).rows) {
                if (!row.buttons.isEmpty()) {
                    return true;
                }
            }
        }
        return false;
    }

    /** Links to the post's own channel and to its posts. */
    private void addChannelLinks(ArrayList<String> sites, long dialogId) {
        sites.add("t.me/c/" + -dialogId);
        final TLRPC.Chat chat = controller.getMessagesController().getChat(-dialogId);
        if (chat == null) {
            return;
        }
        if (!TextUtils.isEmpty(chat.username)) {
            addChannelLinks(sites, chat.username);
        }
        if (chat.usernames != null) {
            for (TLRPC.TL_username username : chat.usernames) {
                if (!TextUtils.isEmpty(username.username)) {
                    addChannelLinks(sites, username.username);
                }
            }
        }
    }

    private static void addChannelLinks(ArrayList<String> sites, String username) {
        final String name = username.toLowerCase(Locale.ROOT);
        sites.add("t.me/" + name);
        sites.add("t.me/s/" + name);
        sites.add("telegram.me/" + name);
        sites.add("telegram.dog/" + name);
        sites.add(name + ".t.me");
    }

    /** There is nothing but links in the post: neither other words nor media. */
    private static boolean isOnlyLinks(MessageObject message) {
        final TLRPC.MessageMedia media = message.messageOwner.media;
        if (media != null && !(media instanceof TLRPC.TL_messageMediaEmpty) && !(media instanceof TLRPC.TL_messageMediaWebPage)) {
            return false;
        }
        final String text = message.messageOwner.message;
        if (TextUtils.isEmpty(text)) {
            return false;
        }
        final StringBuilder rest = new StringBuilder(text);
        for (TLRPC.MessageEntity entity : message.messageOwner.entities) {
            if (entity instanceof TLRPC.TL_messageEntityUrl || entity instanceof TLRPC.TL_messageEntityTextUrl || entity instanceof TLRPC.TL_messageEntityMention ||
                    entity instanceof TLRPC.TL_messageEntityMentionName || entity instanceof TLRPC.TL_inputMessageEntityMentionName) {
                for (int i = Math.max(0, entity.offset); i < Math.min(rest.length(), entity.offset + entity.length); i++) {
                    rest.setCharAt(i, ' ');
                }
            }
        }
        for (int i = 0; i < rest.length(); i++) {
            if (Character.isLetterOrDigit(rest.charAt(i))) {
                return false;
            }
        }
        return true;
    }

    private static int countLinks(MessageObject message, ArrayList<String> sites) {
        final String text = message.messageOwner.message;
        int count = 0;
        for (TLRPC.MessageEntity entity : message.messageOwner.entities) {
            if (entity instanceof TLRPC.TL_messageEntityMentionName || entity instanceof TLRPC.TL_inputMessageEntityMentionName) {
                count++;
                continue;
            }
            final String link;
            if (entity instanceof TLRPC.TL_messageEntityTextUrl) {
                link = entity.url;
            } else if ((entity instanceof TLRPC.TL_messageEntityUrl || entity instanceof TLRPC.TL_messageEntityMention) && text != null && entity.offset >= 0 && entity.offset + entity.length <= text.length()) {
                link = text.substring(entity.offset, entity.offset + entity.length);
            } else {
                continue;
            }
            if (!isLinkToSite(normalizeSite(link), sites)) {
                count++;
            }
        }
        // the buttons under the post are links too
        if (message.messageOwner.reply_markup instanceof TLRPC.TL_replyInlineMarkup) {
            for (TL_keyboard.KeyboardInlineButtonRow row : ((TLRPC.TL_replyInlineMarkup) message.messageOwner.reply_markup).rows) {
                for (TL_keyboard.KeyboardInlineButton button : row.buttons) {
                    if (TextUtils.isEmpty(button.getUrl()) || !isLinkToSite(normalizeSite(button.getUrl()), sites)) {
                        count++;
                    }
                }
            }
        }
        return count;
    }

    /** "https://www.youtube.com/" and "YouTube.com" are "youtube.com", "@name" is "t.me/name". */
    public static String normalizeSite(String link) {
        if (link == null) {
            return "";
        }
        String site = link.trim().toLowerCase(Locale.ROOT);
        if (site.startsWith("@")) {
            return "t.me/" + site.substring(1);
        }
        final int scheme = site.indexOf("://");
        if (scheme >= 0) {
            site = site.substring(scheme + 3);
        }
        if (site.startsWith("www.")) {
            site = site.substring(4);
        }
        while (site.endsWith("/")) {
            site = site.substring(0, site.length() - 1);
        }
        return site;
    }

    private static boolean isLinkToSite(String link, ArrayList<String> sites) {
        int end = 0;
        while (end < link.length() && "/?#:".indexOf(link.charAt(end)) < 0) {
            end++;
        }
        final String host = link.substring(0, end);
        for (int i = 0; i < sites.size(); i++) {
            final String site = sites.get(i);
            if (site.indexOf('/') >= 0) {
                if (link.equals(site) || link.startsWith(site) && "/?#".indexOf(link.charAt(site.length())) >= 0) {
                    return true;
                }
            } else if (host.equals(site) || host.endsWith("." + site) || site.indexOf('.') < 0 && (host.startsWith(site + ".") || host.contains("." + site + "."))) {
                return true;
            }
        }
        return false;
    }

    /** Case, "ё" and the number of spaces make no difference. */
    public static String normalizeText(CharSequence text) {
        return text == null ? "" : text.toString().toLowerCase(Locale.ROOT).replace('ё', 'е').replaceAll("[\\s\\u00A0]+", " ").trim();
    }

    private static boolean hasWord(MessageObject message, ArrayList<String> words) {
        final StringBuilder text = new StringBuilder();
        if (!TextUtils.isEmpty(message.messageOwner.message)) {
            text.append(message.messageOwner.message);
        }
        if (message.messageOwner.media instanceof TLRPC.TL_messageMediaPoll) {
            final TLRPC.Poll poll = ((TLRPC.TL_messageMediaPoll) message.messageOwner.media).poll;
            text.append('\n').append(poll.question.text);
            for (TLRPC.PollAnswer answer : poll.answers) {
                text.append('\n').append(answer.text.text);
            }
        }
        final String normalized = normalizeText(text);
        for (int i = 0; i < words.size(); i++) {
            if (hasWholeWord(normalized, normalizeText(words.get(i)))) {
                return true;
            }
        }
        return false;
    }

    /** The word is not a part of a longer one: "кот" is not in "который". */
    private static boolean hasWholeWord(String text, String word) {
        if (word.isEmpty()) {
            return false;
        }
        for (int start = text.indexOf(word); start >= 0; start = text.indexOf(word, start + 1)) {
            final int end = start + word.length();
            final boolean startsWord = start == 0 || !Character.isLetterOrDigit(word.charAt(0)) || !Character.isLetterOrDigit(text.charAt(start - 1));
            final boolean endsWord = end == text.length() || !Character.isLetterOrDigit(word.charAt(word.length() - 1)) || !Character.isLetterOrDigit(text.charAt(end));
            if (startsWord && endsWord) {
                return true;
            }
        }
        return false;
    }
}
