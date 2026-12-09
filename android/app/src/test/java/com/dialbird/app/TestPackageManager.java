package com.dialbird.app;

import android.content.ComponentName;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.ActivityInfo;
import android.content.pm.ApplicationInfo;
import android.content.pm.ChangedPackages;
import android.content.pm.FeatureInfo;
import android.content.pm.InstrumentationInfo;
import android.content.pm.PackageInfo;
import android.content.pm.PackageInstaller;
import android.content.pm.PackageManager;
import android.content.pm.PermissionGroupInfo;
import android.content.pm.PermissionInfo;
import android.content.pm.ProviderInfo;
import android.content.pm.ResolveInfo;
import android.content.pm.ServiceInfo;
import android.content.pm.SharedLibraryInfo;
import android.content.pm.VersionedPackage;
import android.content.res.Resources;
import android.content.res.XmlResourceParser;
import android.graphics.Rect;
import android.graphics.drawable.Drawable;
import android.os.UserHandle;

import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * Pure-JVM {@link PackageManager} test double allowing unit tests to configure system features
 * without Robolectric.
 */
public final class TestPackageManager extends PackageManager {
    private Set<String> features;

    public TestPackageManager() {
        this.features = new HashSet<>();
    }

    public TestPackageManager(Set<String> features) {
        this.features = new HashSet<>(features);
    }

    public void setFeatures(Set<String> features) {
        this.features = new HashSet<>(features);
    }

    @Override
    public boolean hasSystemFeature(String name) {
        return name != null && features != null && features.contains(name);
    }

    @Override
    public boolean hasSystemFeature(String name, int version) {
        return hasSystemFeature(name);
    }

    @Override public PackageInfo getPackageInfo(String packageName, int flags) throws NameNotFoundException { throw new NameNotFoundException(); }
    @Override public PackageInfo getPackageInfo(VersionedPackage versionedPackage, int flags) throws NameNotFoundException { throw new NameNotFoundException(); }
    @Override public String[] currentToCanonicalPackageNames(String[] names) { return names; }
    @Override public String[] canonicalToCurrentPackageNames(String[] names) { return names; }
    @Override public Intent getLaunchIntentForPackage(String packageName) { return null; }
    @Override public Intent getLeanbackLaunchIntentForPackage(String packageName) { return null; }
    @Override public int[] getPackageGids(String packageName) throws NameNotFoundException { throw new NameNotFoundException(); }
    @Override public int[] getPackageGids(String packageName, int flags) throws NameNotFoundException { throw new NameNotFoundException(); }
    @Override public int getPackageUid(String packageName, int flags) throws NameNotFoundException { throw new NameNotFoundException(); }
    @Override public PermissionInfo getPermissionInfo(String name, int flags) throws NameNotFoundException { throw new NameNotFoundException(); }
    @Override public List<PermissionInfo> queryPermissionsByGroup(String group, int flags) { return Collections.emptyList(); }
    @Override public PermissionGroupInfo getPermissionGroupInfo(String name, int flags) throws NameNotFoundException { throw new NameNotFoundException(); }
    @Override public List<PermissionGroupInfo> getAllPermissionGroups(int flags) { return Collections.emptyList(); }
    @Override public ApplicationInfo getApplicationInfo(String packageName, int flags) throws NameNotFoundException { throw new NameNotFoundException(); }
    @Override public ActivityInfo getActivityInfo(ComponentName component, int flags) throws NameNotFoundException { throw new NameNotFoundException(); }
    @Override public ActivityInfo getReceiverInfo(ComponentName component, int flags) throws NameNotFoundException { throw new NameNotFoundException(); }
    @Override public ServiceInfo getServiceInfo(ComponentName component, int flags) throws NameNotFoundException { throw new NameNotFoundException(); }
    @Override public ProviderInfo getProviderInfo(ComponentName component, int flags) throws NameNotFoundException { throw new NameNotFoundException(); }
    @Override public List<PackageInfo> getInstalledPackages(int flags) { return Collections.emptyList(); }
    @Override public List<PackageInfo> getPackagesHoldingPermissions(String[] permissions, int flags) { return Collections.emptyList(); }
    @Override public int checkPermission(String permName, String pkgName) { return PERMISSION_DENIED; }
    @Override public boolean isPermissionRevokedByPolicy(String permName, String pkgName) { return false; }
    @Override public boolean addPermission(PermissionInfo info) { return false; }
    @Override public boolean addPermissionAsync(PermissionInfo info) { return false; }
    @Override public void removePermission(String name) {}
    @Override public int checkSignatures(String pkg1, String pkg2) { return SIGNATURE_NO_MATCH; }
    @Override public int checkSignatures(int uid1, int uid2) { return SIGNATURE_NO_MATCH; }
    @Override public String[] getPackagesForUid(int uid) { return null; }
    @Override public String getNameForUid(int uid) { return null; }
    @Override public List<ApplicationInfo> getInstalledApplications(int flags) { return Collections.emptyList(); }
    @Override public boolean isInstantApp() { return false; }
    @Override public boolean isInstantApp(String packageName) { return false; }
    @Override public int getInstantAppCookieMaxBytes() { return 0; }
    @Override public byte[] getInstantAppCookie() { return new byte[0]; }
    @Override public void clearInstantAppCookie() {}
    @Override public void updateInstantAppCookie(byte[] cookie) {}
    @Override public String[] getSystemSharedLibraryNames() { return new String[0]; }
    @Override public List<SharedLibraryInfo> getSharedLibraries(int flags) { return Collections.emptyList(); }
    @Override public ChangedPackages getChangedPackages(int sequenceNumber) { return null; }
    @Override public FeatureInfo[] getSystemAvailableFeatures() { return new FeatureInfo[0]; }
    @Override public ResolveInfo resolveActivity(Intent intent, int flags) { return null; }
    @Override public List<ResolveInfo> queryIntentActivities(Intent intent, int flags) { return Collections.emptyList(); }
    @Override public List<ResolveInfo> queryIntentActivityOptions(ComponentName caller, Intent[] specifics, Intent intent, int flags) { return Collections.emptyList(); }
    @Override public List<ResolveInfo> queryBroadcastReceivers(Intent intent, int flags) { return Collections.emptyList(); }
    @Override public ResolveInfo resolveService(Intent intent, int flags) { return null; }
    @Override public List<ResolveInfo> queryIntentServices(Intent intent, int flags) { return Collections.emptyList(); }
    @Override public List<ResolveInfo> queryIntentContentProviders(Intent intent, int flags) { return Collections.emptyList(); }
    @Override public ProviderInfo resolveContentProvider(String name, int flags) { return null; }
    @Override public List<ProviderInfo> queryContentProviders(String processName, int uid, int flags) { return Collections.emptyList(); }
    @Override public InstrumentationInfo getInstrumentationInfo(ComponentName className, int flags) throws NameNotFoundException { throw new NameNotFoundException(); }
    @Override public List<InstrumentationInfo> queryInstrumentation(String targetPackage, int flags) { return Collections.emptyList(); }
    @Override public Drawable getDrawable(String packageName, int resid, ApplicationInfo appInfo) { return null; }
    @Override public Drawable getActivityIcon(ComponentName activityName) throws NameNotFoundException { throw new NameNotFoundException(); }
    @Override public Drawable getActivityIcon(Intent intent) throws NameNotFoundException { throw new NameNotFoundException(); }
    @Override public Drawable getActivityBanner(ComponentName activityName) throws NameNotFoundException { throw new NameNotFoundException(); }
    @Override public Drawable getActivityBanner(Intent intent) throws NameNotFoundException { throw new NameNotFoundException(); }
    @Override public Drawable getDefaultActivityIcon() { return null; }
    @Override public Drawable getApplicationIcon(ApplicationInfo info) { return null; }
    @Override public Drawable getApplicationIcon(String packageName) throws NameNotFoundException { throw new NameNotFoundException(); }
    @Override public Drawable getApplicationBanner(ApplicationInfo info) { return null; }
    @Override public Drawable getApplicationBanner(String packageName) throws NameNotFoundException { throw new NameNotFoundException(); }
    @Override public Drawable getActivityLogo(ComponentName activityName) throws NameNotFoundException { throw new NameNotFoundException(); }
    @Override public Drawable getActivityLogo(Intent intent) throws NameNotFoundException { throw new NameNotFoundException(); }
    @Override public Drawable getApplicationLogo(ApplicationInfo info) { return null; }
    @Override public Drawable getApplicationLogo(String packageName) throws NameNotFoundException { throw new NameNotFoundException(); }
    @Override public Drawable getUserBadgedIcon(Drawable icon, UserHandle user) { return icon; }
    @Override public Drawable getUserBadgedDrawableForDensity(Drawable drawable, UserHandle user, Rect badgeLocation, int badgeDensity) { return drawable; }
    @Override public CharSequence getUserBadgedLabel(CharSequence label, UserHandle user) { return label; }
    @Override public CharSequence getText(String packageName, int resid, ApplicationInfo appInfo) { return null; }
    @Override public XmlResourceParser getXml(String packageName, int resid, ApplicationInfo appInfo) { return null; }
    @Override public CharSequence getApplicationLabel(ApplicationInfo info) { return ""; }
    @Override public Resources getResourcesForActivity(ComponentName activityName) throws NameNotFoundException { throw new NameNotFoundException(); }
    @Override public Resources getResourcesForApplication(ApplicationInfo app) throws NameNotFoundException { throw new NameNotFoundException(); }
    @Override public Resources getResourcesForApplication(String appPackageName) throws NameNotFoundException { throw new NameNotFoundException(); }
    @Override public void verifyPendingInstall(int id, int verificationCode) {}
    @Override public void extendVerificationTimeout(int id, int verificationCodeAtTimeout, long millisecondsAfterTimeout) {}
    @Override public void setInstallerPackageName(String targetPackage, String installerPackageName) {}
    @Override public String getInstallerPackageName(String packageName) { return null; }
    @Override public void addPackageToPreferred(String packageName) {}
    @Override public void removePackageFromPreferred(String packageName) {}
    @Override public List<PackageInfo> getPreferredPackages(int flags) { return Collections.emptyList(); }
    @Override public void addPreferredActivity(IntentFilter filter, int match, ComponentName[] set, ComponentName activity) {}
    @Override public void clearPackagePreferredActivities(String packageName) {}
    @Override public int getPreferredActivities(List<IntentFilter> outFilters, List<ComponentName> outActivities, String packageName) { return 0; }
    @Override public void setComponentEnabledSetting(ComponentName componentName, int newState, int flags) {}
    @Override public int getComponentEnabledSetting(ComponentName componentName) { return COMPONENT_ENABLED_STATE_DEFAULT; }
    @Override public void setApplicationEnabledSetting(String packageName, int newState, int flags) {}
    @Override public int getApplicationEnabledSetting(String packageName) { return COMPONENT_ENABLED_STATE_DEFAULT; }
    @Override public boolean isSafeMode() { return false; }
    @Override public void setApplicationCategoryHint(String packageName, int categoryHint) {}
    @Override public PackageInstaller getPackageInstaller() { return null; }
    @Override public boolean canRequestPackageInstalls() { return false; }
}
