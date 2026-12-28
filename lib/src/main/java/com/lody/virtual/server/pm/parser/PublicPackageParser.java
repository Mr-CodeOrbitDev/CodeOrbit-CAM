package com.lody.virtual.server.pm.parser;

import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.ActivityInfo;
import android.content.pm.ApplicationInfo;
import android.content.pm.InstrumentationInfo;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.pm.PermissionGroupInfo;
import android.content.pm.PermissionInfo;
import android.content.pm.ProviderInfo;
import android.content.pm.ServiceInfo;
import android.content.pm.Signature;
import android.content.pm.SigningInfo;
import android.os.Build;
import android.os.Bundle;
import android.os.PatternMatcher;
import android.util.Xml;

import android.content.pm.PackageParser;

import net.dongliu.apk.parser.ApkFile;

import org.xmlpull.v1.XmlPullParser;
import org.xmlpull.v1.XmlPullParserException;

import java.io.File;
import java.io.IOException;
import java.io.StringReader;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * API 34+ package metadata reader.
 *
 * Uses PackageManager.getPackageArchiveInfo (public Android API) for the
 * framework-owned PackageInfo/ApplicationInfo/signing model and apk-parser
 * only to decode binary manifest intent filters and split declarations.
 * The current VirtualApp cache adapter still uses legacy PackageParser model types;\n * this reader avoids hidden parsePackage()/collectCertificates() entry points but\n * is not yet fully independent of hidden framework component classes.
 */
final class PublicPackageParser {
    private static final String ANDROID_NS = "http://schemas.android.com/apk/res/android";
    private static final String TAG = "PublicPackageParser";

    private PublicPackageParser() { }

    static VPackage parse(File input, PackageManager packageManager) throws Exception {
        if (input == null || packageManager == null) {
            throw new IllegalArgumentException("APK file and PackageManager are required");
        }

        File baseApk;
        List<File> splitApks = new ArrayList<>();
        if (input.isDirectory()) {
            baseApk = new File(input, "base.apk");
            if (!baseApk.isFile()) {
                throw new IOException("Split APK directory must contain base.apk: " + input);
            }
            File[] files = input.listFiles((dir, name) -> name.toLowerCase(java.util.Locale.US).endsWith(".apk"));
            if (files == null) throw new IOException("Unable to list APK directory: " + input);
            for (File file : files) {
                if (!file.equals(baseApk)) splitApks.add(file);
            }
            Collections.sort(splitApks, Comparator.comparing(File::getName));
        } else {
            baseApk = input;
            if ("base.apk".equalsIgnoreCase(input.getName()) && input.getParentFile() != null) {
                File[] siblings = input.getParentFile().listFiles(
                        (dir, name) -> name.toLowerCase(java.util.Locale.US).endsWith(".apk")
                                && !"base.apk".equalsIgnoreCase(name));
                if (siblings != null) {
                    splitApks.addAll(Arrays.asList(siblings));
                    Collections.sort(splitApks, Comparator.comparing(File::getName));
                }
            }
        }
        if (!baseApk.isFile() || !baseApk.canRead()) {
            throw new IOException("APK is missing or unreadable: " + baseApk);
        }

        int flags = PackageManager.GET_ACTIVITIES
                | PackageManager.GET_RECEIVERS
                | PackageManager.GET_SERVICES
                | PackageManager.GET_PROVIDERS
                | PackageManager.GET_PERMISSIONS
                | PackageManager.GET_META_DATA
                | PackageManager.GET_CONFIGURATIONS
                | PackageManager.GET_INSTRUMENTATION
                | PackageManager.GET_SHARED_LIBRARY_FILES;
        if (Build.VERSION.SDK_INT >= 28) {
            flags |= PackageManager.GET_SIGNING_CERTIFICATES;
        } else {
            flags |= PackageManager.GET_SIGNATURES;
        }

        // Installed split packages must be read as one PackageInfo. Some Android
        // releases return null or incomplete metadata from getPackageArchiveInfo()
        // when it is called on an individual config/feature split APK. Prefer the
        // PackageManager's already-validated installed package record when the
        // supplied source directory is an installed package directory.
        PackageInfo installedInfo = findInstalledPackageInfo(packageManager, input, baseApk, flags);
        boolean usingInstalledInfo = installedInfo != null;
        PackageInfo baseInfo = usingInstalledInfo
                ? installedInfo
                : packageManager.getPackageArchiveInfo(baseApk.getAbsolutePath(), flags);
        if (baseInfo == null || baseInfo.packageName == null) {
            throw new IOException("Android PackageManager could not parse base APK: " + baseApk);
        }

        if (usingInstalledInfo && baseInfo.applicationInfo != null
                && baseInfo.applicationInfo.splitSourceDirs != null) {
            splitApks.clear();
            for (String splitPath : baseInfo.applicationInfo.splitSourceDirs) {
                if (splitPath != null) splitApks.add(new File(splitPath));
            }
        }

        List<ManifestData> manifests = new ArrayList<>();
        manifests.add(readManifest(baseApk));
        List<String> splitNames = new ArrayList<>();
        List<String> splitPaths = new ArrayList<>();

        for (File split : splitApks) {
            PackageInfo splitInfo = null;
            if (!usingInstalledInfo) {
                splitInfo = packageManager.getPackageArchiveInfo(split.getAbsolutePath(), flags);
                if (splitInfo == null || !baseInfo.packageName.equals(splitInfo.packageName)) {
                    throw new IOException("Split APK cannot be validated by public PackageManager API: " + split);
                }
                if (splitInfo.versionCode != baseInfo.versionCode
                        || !sameSigners(readSignatures(baseInfo), readSignatures(splitInfo))) {
                    throw new SecurityException("Split APK package version or signer does not match base APK: " + split);
                }
            }
            if (!split.isFile() || !split.canRead()) {
                throw new IOException("Installed split APK is missing or unreadable: " + split);
            }
            ManifestData splitManifest = readManifest(split);
            if (splitManifest.splitName == null || splitManifest.splitName.length() == 0) {
                throw new IOException("Split APK has no manifest split name: " + split);
            }
            if (splitNames.contains(splitManifest.splitName)) {
                throw new IOException("Duplicate split name: " + splitManifest.splitName);
            }
            splitNames.add(splitManifest.splitName);
            splitPaths.add(split.getAbsolutePath());
            manifests.add(splitManifest);
            if (splitInfo != null) mergePackageInfo(baseInfo, splitInfo);
        }

        PackageParser parser = new PackageParser();
        PackageParser.Package parsed = parser.new Package();
        parsed.packageName = baseInfo.packageName;
        parsed.applicationInfo = baseInfo.applicationInfo == null
                ? null : new ApplicationInfo(baseInfo.applicationInfo);
        if (parsed.applicationInfo == null) {
            throw new IOException("PackageManager returned no ApplicationInfo for " + baseInfo.packageName);
        }
        parsed.applicationInfo.packageName = baseInfo.packageName;
        parsed.applicationInfo.sourceDir = baseApk.getAbsolutePath();
        parsed.applicationInfo.publicSourceDir = baseApk.getAbsolutePath();
        if (!splitPaths.isEmpty()) {
            String[] paths = splitPaths.toArray(new String[0]);
            parsed.applicationInfo.splitSourceDirs = paths;
            parsed.applicationInfo.splitPublicSourceDirs = paths;
        }
        parsed.mAppMetaData = parsed.applicationInfo.metaData == null
                ? new Bundle() : new Bundle(parsed.applicationInfo.metaData);
        parsed.mVersionCode = baseInfo.versionCode;
        parsed.mVersionName = baseInfo.versionName;
        parsed.mSharedUserId = manifests.get(0).sharedUserId;
        parsed.mSharedUserLabel = manifests.get(0).sharedUserLabel;
        parsed.usesLibraries = new ArrayList<>();
        parsed.usesOptionalLibraries = new ArrayList<>();
        mergeLibraries(parsed, manifests);
        parsed.configPreferences = baseInfo.configPreferences == null
                ? new ArrayList<>() : new ArrayList<>(Arrays.asList(baseInfo.configPreferences));
        parsed.reqFeatures = baseInfo.reqFeatures == null
                ? new ArrayList<>() : new ArrayList<>(Arrays.asList(baseInfo.reqFeatures));
        parsed.codePath = input.getAbsolutePath();
        parsed.baseCodePath = baseApk.getAbsolutePath();
        parsed.splitNames = splitNames.isEmpty() ? null : splitNames.toArray(new String[0]);
        parsed.splitCodePaths = splitPaths.isEmpty() ? null : splitPaths.toArray(new String[0]);

        if (baseInfo.requestedPermissions != null) {
            parsed.requestedPermissions.addAll(Arrays.asList(baseInfo.requestedPermissions));
        }
        Signature[] signatures = readSignatures(baseInfo);
        if (signatures.length == 0) {
            throw new SecurityException("PackageManager returned no APK signing certificates for " + baseInfo.packageName);
        }
        parsed.mSignatures = signatures;

        Map<String, ComponentRecord> components = new HashMap<>();
        addActivities(parser, parsed, baseInfo.activities, components, "activity");
        addActivities(parser, parsed, baseInfo.receivers, components, "receiver");
        addServices(parser, parsed, baseInfo.services, components);
        addProviders(parser, parsed, baseInfo.providers, components);
        addPermissions(parser, parsed, baseInfo.permissions);
        addInstrumentation(parser, parsed, baseInfo.instrumentation);

        for (ManifestData manifest : manifests) {
            parseIntentFilters(parser, manifest.xml, components, parsed);
        }

        VPackage result = PackageParserEx.buildPackageCache(parsed, baseInfo.signingInfo);
        result.codePath = input.getAbsolutePath();
        result.baseCodePath = baseApk.getAbsolutePath();
        result.splitNames = parsed.splitNames;
        result.splitCodePaths = parsed.splitCodePaths;
        result.signingInfo = baseInfo.signingInfo;
        result.mSignatures = signatures;
        return result;
    }

    private static PackageInfo findInstalledPackageInfo(PackageManager packageManager,
                                                         File input, File baseApk, int flags) {
        if (input == null || !input.isDirectory()) return null;
        try {
            String expectedBase = baseApk.getCanonicalPath();
            String expectedDirectory = input.getCanonicalPath();
            List<PackageInfo> installed = packageManager.getInstalledPackages(flags);
            if (installed == null) return null;
            for (PackageInfo info : installed) {
                if (info == null || info.applicationInfo == null
                        || info.applicationInfo.sourceDir == null) continue;
                File source = new File(info.applicationInfo.sourceDir);
                if (expectedBase.equals(source.getCanonicalPath())
                        && expectedDirectory.equals(source.getParentFile().getCanonicalPath())) {
                    return packageManager.getPackageInfo(info.packageName, flags);
                }
            }
        } catch (Throwable error) {
            android.util.Log.w(TAG, "Unable to resolve installed split package metadata; using archive parser", error);
        }
        return null;
    }

    private static boolean sameSigners(Signature[] first, Signature[] second) {
        if (first == null || second == null || first.length != second.length) return false;
        java.util.Set<String> values = new java.util.HashSet<>();
        for (Signature signature : first) if (signature != null) values.add(signature.toCharsString());
        for (Signature signature : second) {
            if (signature == null || !values.remove(signature.toCharsString())) return false;
        }
        return values.isEmpty();
    }

    private static Signature[] readSignatures(PackageInfo info) {
        if (Build.VERSION.SDK_INT >= 28 && info.signingInfo != null) {
            Signature[] current = info.signingInfo.getApkContentsSigners();
            if (current != null && current.length > 0) return current;
            Signature[] history = info.signingInfo.getSigningCertificateHistory();
            return history == null ? new Signature[0] : history;
        }
        return info.signatures == null ? new Signature[0] : info.signatures;
    }

    private static void mergePackageInfo(PackageInfo base, PackageInfo split) {
        base.activities = concat(base.activities, split.activities);
        base.receivers = concat(base.receivers, split.receivers);
        base.services = concat(base.services, split.services);
        base.providers = concat(base.providers, split.providers);
        base.permissions = concat(base.permissions, split.permissions);
        base.instrumentation = concat(base.instrumentation, split.instrumentation);
        base.requestedPermissions = concat(base.requestedPermissions, split.requestedPermissions);
    }

    private static <T> T[] concat(T[] first, T[] second) {
        if (first == null || first.length == 0) return second;
        if (second == null || second.length == 0) return first;
        T[] result = Arrays.copyOf(first, first.length + second.length);
        System.arraycopy(second, 0, result, first.length, second.length);
        return result;
    }

    private static void addActivities(PackageParser parser, PackageParser.Package target,
                                      ActivityInfo[] infos, Map<String, ComponentRecord> index,
                                      String kind) {
        if (infos == null) return;
        for (ActivityInfo info : infos) {
            if (info == null || info.name == null) continue;
            PackageParser.Activity component = new PackageParser.Activity();
            component.info = info;
            component.className = info.name;
            component.metaData = info.metaData;
            component.intents = new ArrayList<>();
            if ("receiver".equals(kind)) target.receivers.add(component);
            else target.activities.add(component);
            index.put(key(kind, info.name, target.packageName),
                    new ComponentRecord(kind, component));
        }
    }

    private static void addServices(PackageParser parser, PackageParser.Package target,
                                    ServiceInfo[] infos, Map<String, ComponentRecord> index) {
        if (infos == null) return;
        for (ServiceInfo info : infos) {
            if (info == null || info.name == null) continue;
            PackageParser.Service component = parser.new Service();
            component.info = info;
            component.className = info.name;
            component.metaData = info.metaData;
            component.intents = new ArrayList<>();
            target.services.add(component);
            index.put(key("service", info.name, target.packageName),
                    new ComponentRecord("service", component));
        }
    }

    private static void addProviders(PackageParser parser, PackageParser.Package target,
                                     ProviderInfo[] infos, Map<String, ComponentRecord> index) {
        if (infos == null) return;
        for (ProviderInfo info : infos) {
            if (info == null || info.name == null) continue;
            PackageParser.Provider component = parser.new Provider();
            component.info = info;
            component.className = info.name;
            component.metaData = info.metaData;
            component.intents = new ArrayList<>();
            target.providers.add(component);
            index.put(key("provider", info.name, target.packageName),
                    new ComponentRecord("provider", component));
        }
    }

    private static void addPermissions(PackageParser parser, PackageParser.Package target,
                                       PermissionInfo[] infos) {
        if (infos == null) return;
        for (PermissionInfo info : infos) {
            if (info == null || info.name == null) continue;
            PackageParser.Permission component = parser.new Permission();
            component.info = info;
            component.className = info.name;
            component.metaData = info.metaData;
            component.intents = new ArrayList<>();
            target.permissions.add(component);
        }
    }

    private static void addInstrumentation(PackageParser parser, PackageParser.Package target,
                                           InstrumentationInfo[] infos) {
        if (infos == null) return;
        for (InstrumentationInfo info : infos) {
            if (info == null || info.name == null) continue;
            PackageParser.Instrumentation component = parser.new Instrumentation();
            component.info = info;
            component.className = info.name;
            component.metaData = info.metaData;
            component.intents = new ArrayList<>();
            target.instrumentation.add(component);
        }
    }

    private static void parseIntentFilters(PackageParser parser, String xml,
                                           Map<String, ComponentRecord> index,
                                           PackageParser.Package target)
            throws IOException, XmlPullParserException {
        XmlPullParser pull = Xml.newPullParser();
        pull.setInput(new StringReader(xml));
        String currentTag = null;
        ComponentRecord current = null;
        PackageParser.IntentInfo active = null;
        int event;
        while ((event = pull.next()) != XmlPullParser.END_DOCUMENT) {
            if (event == XmlPullParser.START_TAG) {
                String tag = pull.getName();
                if ("activity".equals(tag) || "activity-alias".equals(tag)
                        || "receiver".equals(tag) || "service".equals(tag)
                        || "provider".equals(tag)) {
                    currentTag = tag;
                    String kind = "activity-alias".equals(tag) ? "activity" : tag;
                    String name = pull.getAttributeValue(ANDROID_NS, "name");
                    current = index.get(key(kind, name, target.packageName));
                } else if ("intent-filter".equals(tag) && current != null) {
                    active = newIntentInfo(parser, current);
                    String priority = pull.getAttributeValue(ANDROID_NS, "priority");
                    if (priority != null) active.setPriority(parseInt(priority, 0));
                    String autoVerify = pull.getAttributeValue(ANDROID_NS, "autoVerify");
                    String label = pull.getAttributeValue(ANDROID_NS, "label");
                    if (label != null && !label.startsWith("@")) {
                        active.nonLocalizedLabel = label;
                    }
                    active.labelRes = parseInt(pull.getAttributeValue(ANDROID_NS, "label"), 0);
                    active.icon = parseInt(pull.getAttributeValue(ANDROID_NS, "icon"), 0);
                    active.logo = parseInt(pull.getAttributeValue(ANDROID_NS, "logo"), 0);
                    active.banner = parseInt(pull.getAttributeValue(ANDROID_NS, "banner"), 0);
                } else if (active != null && "action".equals(tag)) {
                    String name = pull.getAttributeValue(ANDROID_NS, "name");
                    if (name != null) active.addAction(name);
                } else if (active != null && "category".equals(tag)) {
                    String name = pull.getAttributeValue(ANDROID_NS, "name");
                    if (name != null) active.addCategory(name);
                } else if (active != null && "data".equals(tag)) {
                    addData(active, pull);
                }
            } else if (event == XmlPullParser.END_TAG) {
                String tag = pull.getName();
                if ("intent-filter".equals(tag) && active != null && current != null) {
                    active.hasDefault = active.hasCategory(Intent.CATEGORY_DEFAULT);
                    current.component.intents.add(active);
                    active = null;
                } else if (tag.equals(currentTag)) {
                    current = null;
                    currentTag = null;
                }
            }
        }
    }

    private static PackageParser.IntentInfo newIntentInfo(PackageParser parser,
                                                           ComponentRecord record) {
        if ("activity".equals(record.kind) || "receiver".equals(record.kind)) {
            PackageParser.ActivityIntentInfo info = parser.new ActivityIntentInfo();
            info.activity = (PackageParser.Activity) record.component;
            return info;
        }
        if ("service".equals(record.kind)) {
            PackageParser.ServiceIntentInfo info = parser.new ServiceIntentInfo();
            info.service = (PackageParser.Service) record.component;
            return info;
        }
        PackageParser.ProviderIntentInfo info = parser.new ProviderIntentInfo();
        info.provider = (PackageParser.Provider) record.component;
        return info;
    }

    private static void addData(IntentFilter filter, XmlPullParser pull) {
        String mime = pull.getAttributeValue(ANDROID_NS, "mimeType");
        if (mime != null) {
            try { filter.addDataType(mime); } catch (IntentFilter.MalformedMimeTypeException ignored) { }
        }
        String scheme = pull.getAttributeValue(ANDROID_NS, "scheme");
        if (scheme != null) filter.addDataScheme(scheme);
        String ssp = pull.getAttributeValue(ANDROID_NS, "schemeSpecificPart");
        if (ssp != null) filter.addDataSchemeSpecificPart(ssp, PatternMatcher.PATTERN_LITERAL);
        String sspPrefix = pull.getAttributeValue(ANDROID_NS, "schemeSpecificPartPrefix");
        if (sspPrefix != null) filter.addDataSchemeSpecificPart(sspPrefix, PatternMatcher.PATTERN_PREFIX);
        String sspPattern = pull.getAttributeValue(ANDROID_NS, "schemeSpecificPartPattern");
        if (sspPattern != null) filter.addDataSchemeSpecificPart(sspPattern, PatternMatcher.PATTERN_SIMPLE_GLOB);
        String host = pull.getAttributeValue(ANDROID_NS, "host");
        String port = pull.getAttributeValue(ANDROID_NS, "port");
        if (host != null) filter.addDataAuthority(host, port);
        String path = pull.getAttributeValue(ANDROID_NS, "path");
        if (path != null) filter.addDataPath(path, PatternMatcher.PATTERN_LITERAL);
        String pathPrefix = pull.getAttributeValue(ANDROID_NS, "pathPrefix");
        if (pathPrefix != null) filter.addDataPath(pathPrefix, PatternMatcher.PATTERN_PREFIX);
        String pathPattern = pull.getAttributeValue(ANDROID_NS, "pathPattern");
        if (pathPattern != null) filter.addDataPath(pathPattern, PatternMatcher.PATTERN_SIMPLE_GLOB);
        if (Build.VERSION.SDK_INT >= 31) {
            String advanced = pull.getAttributeValue(ANDROID_NS, "pathAdvancedPattern");
            if (advanced != null) filter.addDataPath(advanced, PatternMatcher.PATTERN_ADVANCED_GLOB);
        }
    }

    private static String key(String kind, String className, String packageName) {
        if (className == null) return kind + "#";
        String normalized = className.startsWith(".") ? packageName + className
                : className.indexOf('.') < 0 ? packageName + "." + className : className;
        return kind + "#" + normalized;
    }

    private static int parseInt(String value, int fallback) {
        if (value == null) return fallback;
        try {
            if (value.startsWith("@0x")) return (int) Long.parseLong(value.substring(3), 16);
            if (value.startsWith("0x")) return (int) Long.parseLong(value.substring(2), 16);
            return Integer.parseInt(value);
        } catch (NumberFormatException ignored) {
            return fallback;
        }
    }

    private static ManifestData readManifest(File apk) throws IOException {
        try (ApkFile file = new ApkFile(apk)) {
            String xml = file.getManifestXml();
            if (xml == null || xml.length() == 0) {
                throw new IOException("APK has no readable AndroidManifest.xml: " + apk);
            }
            ManifestData data = new ManifestData();
            data.xml = xml;
            XmlPullParser pull = Xml.newPullParser();
            pull.setInput(new StringReader(xml));
            while (pull.next() != XmlPullParser.END_DOCUMENT) {
                if (pull.getEventType() == XmlPullParser.START_TAG && "manifest".equals(pull.getName())) {
                    data.splitName = pull.getAttributeValue(null, "split");
                    data.sharedUserId = pull.getAttributeValue(ANDROID_NS, "sharedUserId");
                    data.sharedUserLabel = parseInt(pull.getAttributeValue(ANDROID_NS, "sharedUserLabel"), 0);
                    break;
                }
                if (pull.getEventType() == XmlPullParser.START_TAG && "uses-library".equals(pull.getName())) {
                    String name = pull.getAttributeValue(ANDROID_NS, "name");
                    String required = pull.getAttributeValue(ANDROID_NS, "required");
                    if (name != null) {
                        if ("false".equals(required)) data.optionalLibraries.add(name);
                        else data.requiredLibraries.add(name);
                    }
                }
            }
            // Parse uses-library declarations in a fresh parser, independent of manifest ordering.
            pull = Xml.newPullParser();
            pull.setInput(new StringReader(xml));
            while (pull.next() != XmlPullParser.END_DOCUMENT) {
                if (pull.getEventType() == XmlPullParser.START_TAG && "uses-library".equals(pull.getName())) {
                    String name = pull.getAttributeValue(ANDROID_NS, "name");
                    String required = pull.getAttributeValue(ANDROID_NS, "required");
                    if (name != null) {
                        if ("false".equals(required)) data.optionalLibraries.add(name);
                        else data.requiredLibraries.add(name);
                    }
                }
            }
            return data;
        } catch (XmlPullParserException error) {
            throw new IOException("Unable to decode manifest for " + apk, error);
        }
    }

    private static void parseIntentFilters(PackageParser parser, String xml,
                                           Map<String, ComponentRecord> index,
                                           PackageParser.Package target,
                                           boolean unused) throws IOException, XmlPullParserException {
        parseIntentFilters(parser, xml, index, target);
    }

    private static void mergeLibraries(PackageParser.Package target, List<ManifestData> manifests) {
        for (ManifestData data : manifests) {
            for (String name : data.requiredLibraries) if (!target.usesLibraries.contains(name)) target.usesLibraries.add(name);
            for (String name : data.optionalLibraries) if (!target.usesOptionalLibraries.contains(name)) target.usesOptionalLibraries.add(name);
        }
    }

    private static final class ComponentRecord {
        final String kind;
        final PackageParser.Component component;
        ComponentRecord(String kind, PackageParser.Component component) {
            this.kind = kind;
            this.component = component;
        }
    }

    private static final class ManifestData {
        String xml;
        String splitName;
        String sharedUserId;
        int sharedUserLabel;
        final List<String> requiredLibraries = new ArrayList<>();
        final List<String> optionalLibraries = new ArrayList<>();
    }
}
