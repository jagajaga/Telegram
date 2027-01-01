package org.telegram.messenger;

import android.content.Context;
import android.os.PowerManager;
import android.os.SystemClock;

import org.telegram.messenger.voip.VoIPService;
import org.telegram.tgnet.TLObject;
import org.telegram.tgnet.TLRPC;
import org.telegram.tlgen.*;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;

/**
 * What may keep the network awake while the app sleeps.
 * <p>
 * The MTProto engine keeps one connection open in sleep so that calls arrive without Google push, and the server sends
 * every update over it: reads, typing, reactions, posts of muted channels. Upstream treated each as a push and kept the
 * network up for 10 s, up to every 30 s. Here only an update worth it does: a call, a message of a chat with
 * notifications on, a mention, and anything not known to be harmless. The others are still processed as they arrive.
 */
public final class BackgroundWakes {

    private static final long MIN_INTERVAL = 30_000;
    private static final long TELEGRAM_SERVICE_DIALOG = 777000;
    private static final int MAX_WAKE_LINES = 60;

    /** Updates nobody has to be told about while the app is closed. A name missing here wakes the network. */
    private static final HashSet<String> QUIET = new HashSet<>(Arrays.asList(
        "updateUserStatus", "updateUserTyping", "updateChatUserTyping", "updateChannelUserTyping", "updateEncryptedChatTyping",
        "updateUserName", "updateUser", "updateUserPhone", "updateUserEmojiStatus", "updateMessageID",
        "updateReadHistoryInbox", "updateReadHistoryOutbox", "updateReadChannelInbox", "updateReadChannelOutbox",
        "updateReadChannelDiscussionInbox", "updateReadChannelDiscussionOutbox", "updateReadMessagesContents",
        "updateChannelReadMessagesContents", "updateReadMonoForumInbox", "updateReadMonoForumOutbox", "updateEncryptedMessagesRead",
        "updateReadStories", "updateReadFeed", "updateReadFeaturedStickers", "updateReadFeaturedEmojiStickers",
        "updateEditMessage", "updateEditChannelMessage", "updateDeleteMessages", "updateDeleteChannelMessages",
        "updateChannelMessageViews", "updateChannelMessageForwards", "updateChannelAvailableMessages",
        "updateMessageReactions", "updateMessagePoll", "updateMessageExtendedMedia", "updateMessageWidgetData",
        "updateWebPage", "updateChannelWebPage", "updateDraftMessage", "updateTranscribedAudio", "updateTranscribedAudioFile",
        "updateDialogPinned", "updatePinnedDialogs", "updateDialogUnreadMark", "updateDialogFilter", "updateDialogFilterOrder",
        "updateDialogFilters", "updateFolderPeers", "updateSavedDialogPinned", "updatePinnedSavedDialogs",
        "updatePinnedMessages", "updatePinnedChannelMessages", "updatePinnedForumTopic", "updatePinnedForumTopics",
        "updateChannel", "updateChat", "updateChatParticipants", "updateChatParticipantAdd", "updateChatParticipantDelete",
        "updateChatParticipantAdmin", "updateChatParticipantRank", "updateChatDefaultBannedRights", "updatePeerSettings",
        "updatePeerBlocked", "updatePeerWallpaper", "updatePeerHistoryTTL", "updateNotifySettings", "updateBotCommands",
        "updateStory", "updateStoryID", "updateStoriesStealthMode", "updateSentStoryReaction",
        "updateGroupCall", "updateGroupCallParticipants", "updateGroupCallMessage", "updateGroupCallEncryptedMessage",
        "updateStickerSets", "updateStickerSetsOrder", "updateNewStickerSet", "updateMoveStickerSetToTop", "updateSavedGifs",
        "updateRecentStickers", "updateFavedStickers", "updateRecentReactions", "updateSavedReactionTags", "updateRecentEmojiStatuses"
    ));

    private static final Object lock = new Object();
    private static final long[] lastWake = new long[UserConfig.MAX_ACCOUNT_COUNT];
    private static final HashMap<String, Integer> received = new HashMap<>();
    private static final HashMap<String, Integer> wakes = new HashMap<>();
    private static final HashMap<String, Integer> requests = new HashMap<>();
    private static int wakeLines;
    private static PowerManager.WakeLock callLock;

    private BackgroundWakes() {
    }

    /** An update arrived from the server (network thread, before it is processed): may it keep the network awake? */
    public static boolean onUpdates(int account, TLGen_Updates updates) {
        String reason;
        try {
            reason = BatteryPolicy.backgroundSyncMode() == BatteryPolicy.SYNC_ALWAYS ? "always" : null;
            final String deserved = reason(account, updates);
            if (deserved != null) {
                reason = deserved;
            }
        } catch (Throwable e) {
            FileLog.e(e);
            reason = "error";
        }
        if (reason == null) {
            return false;
        }
        final boolean call = "call".equals(reason);
        final boolean background = ApplicationLoader.mainInterfacePaused;
        final long now = SystemClock.elapsedRealtime();
        final boolean logLine;
        synchronized (lock) {
            if (!call && lastWake[account] != 0 && now - lastWake[account] < MIN_INTERVAL) {
                return false;
            }
            lastWake[account] = now;
            if (background) {
                count(wakes, reason);
            }
            logLine = background && (call || wakeLines++ < MAX_WAKE_LINES);
        }
        if (call && background) {
            holdForCall();
        }
        if (logLine) {
            BatteryDiary.log("update kept the network awake: " + reason + " (account" + account + ")");
        }
        return true;
    }

    /** Why the update deserves the network, or null. Anything unfamiliar does. */
    private static String reason(int account, TLGen_Updates updates) {
        if (updates instanceof TLGen_Updates_updatesTooLong) {
            countReceived("updatesTooLong");
            return "sync";
        }
        if (updates instanceof TLGen_Updates_updateShortSentMessage) {
            return null;
        }
        if (updates instanceof TLGen_Updates_updateShortMessage || updates instanceof TLGen_Updates_updateShortChatMessage) {
            countReceived("short message");
            if (updates.out) {
                return null;
            }
            final long dialogId = updates instanceof TLGen_Updates_updateShortMessage ? updates.user_id : -updates.chat_id;
            return updates.mentioned ? "mention" : isQuietDialog(account, dialogId, 0) ? null : "message";
        }
        final ArrayList<TLGen_Update> list;
        if (updates instanceof TLGen_Updates_updateShort) {
            list = new ArrayList<>(Collections.singletonList(updates.update));
        } else {
            list = updates.updates;
        }
        String result = null;
        for (int i = 0; i < list.size(); i++) {
            final String reason = reason(account, list.get(i), updates);
            if ("call".equals(reason)) {
                return reason;
            }
            if (result == null) {
                result = reason;
            }
        }
        return result;
    }

    private static String reason(int account, TLGen_Update update, TLGen_Updates updates) {
        if (update == null) {
            return "unknown";
        }
        final String name = update.getName();
        countReceived(name);
        if (update instanceof TLGen_Update_updatePhoneCall || update instanceof TLGen_Update_updatePhoneCallSignalingData) {
            return "call";
        }
        if (VoIPService.getSharedInstance() != null) {
            return "during a call";
        }
        if (update instanceof TLGen_Update_updateNewMessage) {
            return reason(account, ((TLGen_Update_updateNewMessage) update).message, updates);
        }
        if (update instanceof TLGen_Update_updateNewChannelMessage) {
            return reason(account, ((TLGen_Update_updateNewChannelMessage) update).message, updates);
        }
        if (update instanceof TLGen_Update_updateChannelTooLong) {
            return isQuietDialog(account, -((TLGen_Update_updateChannelTooLong) update).channel_id, 0) ? null : "sync";
        }
        return QUIET.contains(name) ? null : name;
    }

    private static String reason(int account, TLRPC.Message message, TLGen_Updates updates) {
        if (message == null || message.peer_id == null) {
            return "unknown message";
        }
        if (message.action instanceof TLGen_MessageAction_messageActionConferenceCall) {
            return "call"; // a group call rings by a message
        }
        if (message.out) {
            return null;
        }
        if (message.mentioned) {
            return "mention";
        }
        final long dialogId = MessageObject.getDialogId(message);
        TLGen_Chat chat = null;
        if (dialogId < 0) {
            chat = MessagesController.getInstance(account).getChat(-dialogId);
            for (int i = 0; chat == null && i < updates.chats.size(); i++) {
                if (updates.chats.get(i).id == -dialogId) {
                    chat = updates.chats.get(i);
                }
            }
        }
        final long topicId = chat != null && chat.forum ? MessageObject.getTopicId(account, message, true) : 0;
        return isQuietDialog(account, dialogId, topicId) ? null : "message";
    }

    private static boolean isQuietDialog(int account, long dialogId, long topicId) {
        return dialogId != TELEGRAM_SERVICE_DIALOG // login codes
            && MessagesController.getInstance(account).isDialogMuted(dialogId, topicId);
    }

    /** Keeps the CPU up until the call is on its way to VoIPService, which holds its own lock from there. */
    private static void holdForCall() {
        try {
            synchronized (lock) {
                if (callLock == null) {
                    final PowerManager pm = (PowerManager) ApplicationLoader.applicationContext.getSystemService(Context.POWER_SERVICE);
                    callLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "telegram:incoming_call_update");
                    callLock.setReferenceCounted(false);
                }
                callLock.acquire(10_000);
            }
        } catch (Throwable e) {
            FileLog.e(e);
        }
    }

    /** A request goes out: in the background each one wakes the network as well. */
    public static void onRequest(TLObject request) {
        if (ApplicationLoader.mainInterfacePaused) {
            synchronized (lock) {
                count(requests, request.getName());
            }
        }
    }

    private static void countReceived(String name) {
        if (ApplicationLoader.mainInterfacePaused) {
            synchronized (lock) {
                count(received, name);
            }
        }
    }

    private static void count(HashMap<String, Integer> counts, String name) {
        final Integer n = counts.get(name);
        counts.put(name, n == null ? 1 : n + 1);
    }

    /** The background session's totals for the battery diary; starts the next count. */
    static String summary() {
        synchronized (lock) {
            final String result = "updates " + describe(received) + "; kept the network awake " + describe(wakes) + "; requests " + describe(requests);
            received.clear();
            wakes.clear();
            requests.clear();
            wakeLines = 0;
            return result;
        }
    }

    private static String describe(HashMap<String, Integer> counts) {
        final ArrayList<Map.Entry<String, Integer>> entries = new ArrayList<>(counts.entrySet());
        Collections.sort(entries, (a, b) -> b.getValue() - a.getValue());
        int total = 0;
        final StringBuilder top = new StringBuilder();
        for (int i = 0; i < entries.size(); i++) {
            total += entries.get(i).getValue();
            if (i < 8) {
                top.append(i == 0 ? " (" : ", ").append(entries.get(i).getKey()).append(' ').append(entries.get(i).getValue());
            }
        }
        return total + (top.length() == 0 ? "" : top.append(')').toString());
    }
}
