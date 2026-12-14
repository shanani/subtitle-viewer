package io.github.shanani.subtitleviewer;

import android.service.notification.NotificationListenerService;

/**
 * Intentionally empty. Declaring a notification listener is what lets the user grant
 * "Notification access", which Android requires before an app may read other apps'
 * media sessions (play state / position). We never read or store notification content.
 */
public class MediaListenerService extends NotificationListenerService { }
