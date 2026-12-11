/*
 * SPDX-FileCopyrightText: 2026 microG Project Team
 * SPDX-License-Identifier: Apache-2.0
 */

package com.google.android.gms.cast;

import android.os.Bundle;

import com.google.android.gms.common.images.WebImage;

import org.microg.safeparcel.AutoSafeParcelable;

import java.util.ArrayList;
import java.util.List;

/**
 * Container class for media metadata.
 */
public class MediaMetadata extends AutoSafeParcelable {
    /**
     * A media type representing generic media content.
     */
    public static final int MEDIA_TYPE_GENERIC = 0;
    /**
     * A media type representing a movie.
     */
    public static final int MEDIA_TYPE_MOVIE = 1;
    /**
     * A media type representing a TV show.
     */
    public static final int MEDIA_TYPE_TV_SHOW = 2;
    /**
     * A media type representing a music track.
     */
    public static final int MEDIA_TYPE_MUSIC_TRACK = 3;
    /**
     * A media type representing a photo.
     */
    public static final int MEDIA_TYPE_PHOTO = 4;
    /**
     * A media type representing an audiobook chapter.
     */
    public static final int MEDIA_TYPE_AUDIOBOOK_CHAPTER = 5;
    /**
     * The smallest media type value that can be assigned for application-defined media types.
     */
    public static final int MEDIA_TYPE_USER = 100;

    @Field(2)
    private List<WebImage> images = new ArrayList<WebImage>();
    @Field(3)
    private Bundle metadata = new Bundle();
    @Field(4)
    private int mediaType;

    public MediaMetadata() {
        this(MEDIA_TYPE_GENERIC);
    }

    public MediaMetadata(int mediaType) {
        this.mediaType = mediaType;
    }

    /**
     * Adds an image to the list of images.
     */
    public void addImage(WebImage image) {
        images.add(image);
    }

    /**
     * Returns the list of images.
     */
    public List<WebImage> getImages() {
        return images;
    }

    public boolean hasImages() {
        return images != null && !images.isEmpty();
    }

    /**
     * Gets the media type.
     */
    public int getMediaType() {
        return mediaType;
    }

    /**
     * Reads the value of a String key.
     */
    public String getString(String key) {
        return metadata.getString(key);
    }

    /**
     * Stores a value in a String key.
     */
    public void putString(String key, String value) {
        metadata.putString(key, value);
    }

    public static final Creator<MediaMetadata> CREATOR = new AutoCreator<MediaMetadata>(MediaMetadata.class);
}
