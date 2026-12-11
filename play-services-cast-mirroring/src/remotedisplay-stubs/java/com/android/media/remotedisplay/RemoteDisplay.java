/*
 * SPDX-FileCopyrightText: 2026 microG Project Team
 * SPDX-License-Identifier: Apache-2.0
 */

package com.android.media.remotedisplay;

/** Stands in for the class in the system's library com.android.media.remotedisplay. */
public class RemoteDisplay {
    public static final int STATUS_NOT_AVAILABLE = 0;
    public static final int STATUS_IN_USE = 1;
    public static final int STATUS_AVAILABLE = 2;
    public static final int STATUS_CONNECTING = 3;
    public static final int STATUS_CONNECTED = 4;

    private final String id;
    private String name;
    private String description;
    private int status = STATUS_NOT_AVAILABLE;
    private int presentationDisplayId = -1;

    public RemoteDisplay(String id, String name) {
        this.id = id;
        this.name = name;
    }

    public String getId() {
        return id;
    }

    public String getName() {
        return name;
    }

    public void setName(String name) {
        this.name = name;
    }

    public String getDescription() {
        return description;
    }

    public void setDescription(String description) {
        this.description = description;
    }

    public int getStatus() {
        return status;
    }

    public void setStatus(int status) {
        this.status = status;
    }

    public int getPresentationDisplayId() {
        return presentationDisplayId;
    }

    public void setPresentationDisplayId(int presentationDisplayId) {
        this.presentationDisplayId = presentationDisplayId;
    }
}
