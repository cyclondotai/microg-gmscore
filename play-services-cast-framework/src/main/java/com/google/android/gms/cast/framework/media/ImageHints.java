/*
 * SPDX-FileCopyrightText: 2026 microG Project Team
 * SPDX-License-Identifier: Apache-2.0
 */

package com.google.android.gms.cast.framework.media;

import org.microg.safeparcel.AutoSafeParcelable;

/**
 * Hints about an image, like its type and the preferred size.
 */
public class ImageHints extends AutoSafeParcelable {
    @Field(2)
    private int type;
    @Field(3)
    private int widthInPixels;
    @Field(4)
    private int heightInPixels;

    private ImageHints() {
    }

    public ImageHints(int type, int widthInPixels, int heightInPixels) {
        this.type = type;
        this.widthInPixels = widthInPixels;
        this.heightInPixels = heightInPixels;
    }

    /**
     * Returns the type of image, one of the {@code ImagePicker.IMAGE_TYPE_*} constants.
     */
    public int getType() {
        return type;
    }

    /**
     * Returns the preferred width of the image, in pixels.
     */
    public int getWidthInPixels() {
        return widthInPixels;
    }

    /**
     * Returns the preferred height of the image, in pixels.
     */
    public int getHeightInPixels() {
        return heightInPixels;
    }

    public static final Creator<ImageHints> CREATOR = new AutoCreator<ImageHints>(ImageHints.class);
}
