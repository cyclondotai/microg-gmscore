/*
 * SPDX-FileCopyrightText: 2026 microG Project Team
 * SPDX-License-Identifier: Apache-2.0
 */

package com.google.android.gms.cast.framework.media;

import org.microg.gms.common.Hide;
import org.microg.safeparcel.AutoSafeParcelable;

/**
 * An action of the media notification.
 */
public class NotificationAction extends AutoSafeParcelable {
    @Field(2)
    private String action;
    @Field(3)
    private int iconResId;
    @Field(4)
    private String contentDescription;

    private NotificationAction() {
    }

    @Hide
    public NotificationAction(String action, int iconResId, String contentDescription) {
        this.action = action;
        this.iconResId = iconResId;
        this.contentDescription = contentDescription;
    }

    /**
     * Returns the action of the broadcast that is sent when the user taps the action.
     */
    public String getAction() {
        return action;
    }

    /**
     * Returns the content description of the action icon.
     */
    public String getContentDescription() {
        return contentDescription;
    }

    /**
     * Returns the resource ID of the action icon, in the resources of the sender app.
     */
    public int getIconResId() {
        return iconResId;
    }

    public static final Creator<NotificationAction> CREATOR = new AutoCreator<NotificationAction>(NotificationAction.class);
}
