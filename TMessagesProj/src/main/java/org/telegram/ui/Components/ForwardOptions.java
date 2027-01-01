package org.telegram.ui.Components;

import static org.telegram.messenger.LocaleController.getString;

import android.content.Context;
import android.text.TextUtils;
import android.view.View;

import org.telegram.messenger.MessageObject;
import org.telegram.messenger.MessagePreviewParams;
import org.telegram.messenger.R;
import org.telegram.messenger.UserConfig;
import org.telegram.ui.ActionBar.Theme;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;

/**
 * "Hide sender's name" and "Hide caption" for a forward whose recipients are picked in a list (the chat picker and the
 * share sheet), where there is no message preview to hold them. The rules are those of {@link MessagePreviewView}:
 * a hidden caption needs a hidden name, and showing the name brings the caption back.
 */
public class ForwardOptions {

    public boolean hideSenderName;
    public boolean hideCaption;

    private final boolean hasCaption;
    private final boolean multipleSenders;
    private final boolean canHideSenderName;
    /** the name was hidden only because the caption was, so it comes back with it */
    private boolean returnSenderName;

    public ForwardOptions(int currentAccount, List<MessageObject> messages) {
        boolean caption = false, article = false;
        final HashSet<Long> senders = new HashSet<>();
        for (MessageObject message : messages) {
            if (message == null) continue;
            caption |= !TextUtils.isEmpty(message.caption);
            article |= message.type == MessageObject.TYPE_ARTICLE;
            senders.add(message.getFromChatId());
        }
        hasCaption = caption;
        multipleSenders = senders.size() > 1;
        canHideSenderName = !article || UserConfig.getInstance(currentAccount).isPremium();
    }

    /** Starts from what was already chosen in the message preview. */
    public ForwardOptions from(MessagePreviewParams params) {
        if (params != null) {
            hideSenderName = params.hideForwardSendersName;
            hideCaption = params.hideCaption;
        }
        return this;
    }

    public void applyTo(MessagePreviewParams params) {
        params.hideForwardSendersName = hideSenderName;
        params.hideCaption = hideCaption;
    }

    public void toggleSenderName() {
        hideSenderName = !hideSenderName;
        returnSenderName = false;
        if (!hideSenderName) {
            hideCaption = false;
        }
    }

    public void toggleCaption() {
        hideCaption = !hideCaption;
        if (hideCaption) {
            if (!hideSenderName) {
                hideSenderName = true;
                returnSenderName = true;
            }
        } else {
            if (returnSenderName) {
                hideSenderName = false;
            }
            returnSenderName = false;
        }
    }

    /** The menu rows; they change in place and leave the menu open. {@code onPremiumNeeded} runs instead of hiding when the account may not. */
    public ArrayList<View> createRows(Context context, Theme.ResourcesProvider resourcesProvider, Runnable onPremiumNeeded) {
        final ArrayList<View> rows = new ArrayList<>();
        final MessagePreviewView.ToggleButton nameRow = new MessagePreviewView.ToggleButton(
            context,
            R.raw.name_hide, getString(multipleSenders ? R.string.ShowSenderNames : R.string.ShowSendersName),
            R.raw.name_show, getString(multipleSenders ? R.string.HideSenderNames : R.string.HideSendersName),
            resourcesProvider
        );
        nameRow.setState(hideSenderName, false);
        rows.add(nameRow);

        final MessagePreviewView.ToggleButton captionRow;
        if (hasCaption) {
            captionRow = new MessagePreviewView.ToggleButton(
                context,
                R.raw.caption_hide, getString(R.string.ShowCaption),
                R.raw.caption_show, getString(R.string.HideCaption),
                resourcesProvider
            );
            captionRow.setState(hideCaption, false);
            rows.add(captionRow);
        } else {
            captionRow = null;
        }

        nameRow.setOnClickListener(v -> {
            if (!canHideSenderName) {
                onPremiumNeeded.run();
                return;
            }
            toggleSenderName();
            nameRow.setState(hideSenderName, true);
            if (captionRow != null) captionRow.setState(hideCaption, true);
        });
        if (captionRow != null) {
            captionRow.setOnClickListener(v -> {
                if (!canHideSenderName) {
                    onPremiumNeeded.run();
                    return;
                }
                toggleCaption();
                nameRow.setState(hideSenderName, true);
                captionRow.setState(hideCaption, true);
            });
        }
        return rows;
    }
}
