// IShelterService.aidl
package xyz.serenitty.silo.services;

import android.content.Intent;
import android.os.Bundle;
import android.os.ResultReceiver;

import xyz.serenitty.silo.services.IAppInstallCallback;
import xyz.serenitty.silo.services.IGetAppsCallback;
import xyz.serenitty.silo.services.ILoadIconCallback;
import xyz.serenitty.silo.services.IStartActivityProxy;
import xyz.serenitty.silo.util.ApplicationInfoWrapper;
import xyz.serenitty.silo.util.UriForwardProxy;

interface IShelterService {
    oneway void stopShelterService(boolean kill);
    // The elapsed-realtime deadline lets the producer skip requests that expired in its queue.
    oneway void getApps(IGetAppsCallback callback, boolean showAll, boolean includeWorkPolicy, long deadline);
    oneway void loadIcon(in ApplicationInfoWrapper info, ILoadIconCallback callback);
    // With blockNetwork, or if the app is on the firewall's list already, Work freezes the installed app until the
    // firewall blocks it (releaseFirewallApps).
    void installApp(in ApplicationInfoWrapper app, IAppInstallCallback callback, boolean blockNetwork);
    void installApk(in UriForwardProxy uri, IAppInstallCallback callback, boolean blockNetwork);
    // Makes a separate app from one in this profile, or makes such a copy again from the app's current version.
    void copyApp(in ApplicationInfoWrapper app, IAppInstallCallback callback, boolean blockNetwork);
    void uninstallApp(in ApplicationInfoWrapper app, IAppInstallCallback callback);
    // Return Android's setApplicationHidden result, so callers report only confirmed changes.
    boolean freezeApp(in ApplicationInfoWrapper app);
    boolean unfreezeApp(in ApplicationInfoWrapper app);
    boolean hasUsageStatsPermission();
    boolean hasSystemAlertPermission();
    boolean hasAllFileAccessPermission();
    // This profile's own File Shuttle opt-in, which its FileShuttleService enforces.
    boolean isFileShuttleEnabled();
    // The revision of the last File Shuttle update this profile applied from the other one.
    long getFileShuttleRevision();
    boolean setCrossProfileWidgetProviderEnabled(String pkgName, boolean enabled);
    // One-way: the service confirms through the proxy, so the client never waits on an unverified Binder.
    oneway void setStartActivityProxy(in IStartActivityProxy proxy);
    void setCrossProfilePackages(in List<String> packages);

    const int REFREEZE_NOTIFICATION_UNAVAILABLE = -1;
    const int REFREEZE_NOTIFICATION_DISABLED = 0;
    const int REFREEZE_NOTIFICATION_ENABLED = 1;
    const int REFREEZE_NOTIFICATION_BLOCKED = 2;
    const int REFREEZE_NOTIFICATION_PAUSED = 3;
    int getRefreezeNotificationSetting(String packageName);
    boolean setRefreezeNotificationEnabled(String packageName, boolean enabled);

    const int CROSS_PROFILE_PICKING_ENABLED = 1;
    const int CROSS_PROFILE_PICKING_RESTRICTED = 2;
    const int CROSS_PROFILE_PICKING_UNKNOWN = -1;
    // A null request reads the state. Only a signed request can change it.
    oneway void requestCrossProfilePicking(in @nullable Intent request, in ResultReceiver reply);

    // Work profile restrictions, a bit set read back from Android.
    const int WORK_SECURITY_SCREEN_CAPTURE = 1;
    const int WORK_SECURITY_CROSS_PROFILE_COPY = 2;
    const int WORK_SECURITY_DEBUGGING = 4;
    const int WORK_SECURITY_UNKNOWN_SOURCES = 8;
    int getWorkSecurityRestrictions();
    // Whether Android reports the requested state afterwards.
    boolean setWorkSecurityRestriction(int restriction, boolean blocked);

    const int WORK_LOCK_UNKNOWN = -1;
    const int WORK_LOCK_NONE = 0;
    const int WORK_LOCK_SAME_AS_SCREEN_LOCK = 1;
    const int WORK_LOCK_SEPARATE = 2;
    int getWorkLockState();

    // DevicePolicyManager.PERMISSION_POLICY_*. Only prompt and auto-deny can be set.
    int getPermissionPolicy();
    boolean setPermissionPolicy(int policy);
    // The runtime permissions a work app requests: string arrays "names" and "labels", int array "grantStates"
    // (DevicePolicyManager.PERMISSION_GRANT_STATE_*) and boolean array "granted". Null if the app is not installed.
    @nullable Bundle getAppPermissions(String packageName);
    boolean setAppPermissionGrantState(String packageName, String permission, int grantState);

    const int PERMISSION_WATCHER_OFF = 0;
    const int PERMISSION_WATCHER_ON = 1;
    // On, but Android blocks Silo's notifications in Work.
    const int PERMISSION_WATCHER_PAUSED = 2;
    int getPermissionWatcherState();
    // False if it cannot notify or schedule its periodic check, so it stays off.
    boolean setPermissionWatcherEnabled(boolean enabled);
    // Compares work apps' permissions now if the watcher is on, for example when Silo comes to the front.
    oneway void requestPermissionWatcherCheck();

    // Unfrozen work apps that provide a VPN service, with labels.
    List<ApplicationInfoWrapper> getVpnApps();
    // The work profile's always-on VPN app, or null if always-on VPN is off.
    @nullable String getAlwaysOnVpnPackage();
    const int VPN_LOCKDOWN_UNKNOWN = -1;
    const int VPN_LOCKDOWN_OFF = 0;
    const int VPN_LOCKDOWN_ON = 1;
    int getAlwaysOnVpnLockdown();
    // A null package turns always-on VPN off. Whether Android reports the requested state afterwards.
    boolean setAlwaysOnVpn(@nullable String packageName, boolean lockdown);

    // Unfreezes every frozen app in this profile that Silo can see: {unfrozen, refused by Android}.
    int[] unfreezeAllApps();

    // Web link routes between the profiles, both off until chosen: the choices saved in Work. WORK_TO_PERSONAL_SUSPENDED
    // if Work to Personal is chosen but Android doesn't route it; only Personal can check Personal to Work's route.
    const int LINKS_WORK_TO_PERSONAL = 1;
    const int LINKS_PERSONAL_TO_WORK = 2;
    const int LINKS_WORK_TO_PERSONAL_SUSPENDED = 4;
    int getCrossProfileLinks();
    // Whether the choice is saved and, for Work to Personal, Android routes it afterwards.
    boolean setCrossProfileLinks(int link, boolean enabled);

    // Personal apps that may read work calendar events, Android 10 and later. Null if Android allows every app;
    // Silo itself never sets that.
    @nullable List<String> getCrossProfileCalendarPackages();
    // Whether Android reports exactly these packages afterwards.
    boolean setCrossProfileCalendarPackages(in List<String> packages);

    // Work apps that Silo freezes each time the device restarts.
    List<String> getRestartFreezePackages();
    // Whether the list is saved.
    boolean setRestartFreezePackages(in List<String> packages);

    // Work apps without network access. Personal sets the rules; Work keeps the list, and freezes these apps after a
    // restart until releaseFirewallApps.
    List<String> getFirewallPackages();
    // Whether the list is saved. Leaves out parts of Android itself and the always-on VPN. Unfreezes an app that leaves
    // the list if it waited for the firewall.
    boolean changeFirewallPackages(in List<String> added, in List<String> removed);
    // The UIDs of the ones among these apps that are installed.
    int[] getFirewallUids(in List<String> packages);
    // The listed apps that stay frozen until the firewall is on.
    List<String> getFirewallHeld();
    // The firewall blocks these UIDs now. False if an app that waited for it stays frozen.
    boolean releaseFirewallApps(in int[] uids);

    // Per-app Work policy on Android 9+. getAppPermissions reports the current value when available.
    boolean setMeteredDataBlocked(String packageName, boolean blocked);

    const int ISOLATION_OFF = 0;
    const int ISOLATION_ON = 1;
    // The saved settings are still available, but not every restriction was confirmed.
    const int ISOLATION_INCOMPLETE = 2;
    int getIsolationState();
    boolean setIsolationEnabled(boolean enabled);
}
