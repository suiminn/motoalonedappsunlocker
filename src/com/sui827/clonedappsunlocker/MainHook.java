package com.sui827.clonedappsunlocker;

import android.app.Application;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.content.res.Resources;
import android.os.Build;

import java.util.Arrays;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.Set;

import de.robv.android.xposed.IXposedHookLoadPackage;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

/**
 * 設定の「Cloned apps」画面で、任意のアプリをクローンできるようにする。
 *
 * クローンできるアプリの一覧は framework-res の array/cloneable_apps にあり、
 * 次のアプリが Resources.getStringArray で読んでいる。
 * - 設定アプリ：「Cloned apps」画面に出すアプリ
 *   （AppStateClonedAppsBridge と ClonedAppsPreferenceController）
 * - Moto のランチャー：クローン側のアプリのうち、アプリ一覧やホーム画面に出すもの
 *   （Utilities.getSupportedCloneApps）。ここを広げないと、
 *   クローンしたアプリが再起動後にランチャーから見えなくなる。
 * アプリ内部のクラスには触れず、このリソースが読まれたときだけ
 * 元の一覧に、ランチャーに出るインストール済みアプリ（システムアプリを除く）を足して返す。
 * リソース名で判定するので、アプリの中身が変わっても壊れにくい。
 *
 * 足すアプリの一覧はキャッシュし、アプリの追加・削除・変更があったときだけ作り直す。
 * （読まれるたびに PackageManager へ問い合わせると、ランチャーで何度も呼ばれて重くなるため）
 */
public class MainHook implements IXposedHookLoadPackage {
    private static final String SETTINGS = "com.android.settings";
    private static final Set<String> TARGETS = new HashSet<>(Arrays.asList(
            SETTINGS,
            "com.motorola.launcher3"));
    private static final String TAG = "[ClonedAppsUnlocker] ";

    private static volatile int cloneableAppsId;

    /** 足すアプリの一覧（元の一覧は含まない）。null なら作り直しが必要。 */
    private static volatile String[] cachedExtra;
    private static final Object LOCK = new Object();
    private static boolean receiverRegistered; // LOCK で保護
    /** 受信機を登録できなかったら true。キャッシュを使わず毎回問い合わせる。 */
    private static volatile boolean disableCache;
    /** アプリが変わるたびに増える。問い合わせ中の変更を検出するのに使う。 */
    private static volatile int generation;

    @Override
    public void handleLoadPackage(XC_LoadPackage.LoadPackageParam lpparam) throws Throwable {
        if (!TARGETS.contains(lpparam.packageName) || !lpparam.isFirstApplication) return;

        cloneableAppsId = Resources.getSystem().getIdentifier("cloneable_apps", "array", "android");
        if (cloneableAppsId == 0) {
            XposedBridge.log(TAG + "array/cloneable_apps not found; doing nothing");
            return;
        }
        XposedBridge.log(TAG + "loaded in " + lpparam.processName
                + ", cloneable_apps=0x" + Integer.toHexString(cloneableAppsId));

        XposedHelpers.findAndHookMethod(Resources.class, "getStringArray", int.class,
                new XC_MethodHook() {
                    @Override
                    protected void afterHookedMethod(MethodHookParam param) {
                        if ((Integer) param.args[0] != cloneableAppsId) return;
                        try {
                            String[] expanded = expand((String[]) param.getResult());
                            if (expanded != null) param.setResult(expanded);
                        } catch (Throwable t) {
                            // 失敗したら元の一覧のままにする
                            XposedBridge.log(TAG + "failed to expand list");
                            XposedBridge.log(t);
                        }
                    }
                });
    }

    /** 元の一覧に、ランチャーに出るシステム以外のアプリを足す。取得できなければ null。 */
    private static String[] expand(String[] original) throws Exception {
        Application app = (Application) Class.forName("android.app.ActivityThread")
                .getMethod("currentApplication").invoke(null);
        if (app == null) return null;

        String[] extra = extraApps(app);
        Set<String> pkgs = new LinkedHashSet<>();
        if (original != null) pkgs.addAll(Arrays.asList(original));
        pkgs.addAll(Arrays.asList(extra));
        return pkgs.toArray(new String[0]);
    }

    /** 足すアプリの一覧を返す。キャッシュがあればそれを使う。 */
    private static String[] extraApps(Application app) {
        String[] extra = cachedExtra;
        if (extra != null) return extra;

        synchronized (LOCK) {
            if (!receiverRegistered) {
                registerPackageReceiver(app);
                receiverRegistered = true;
            }
            extra = cachedExtra;
            if (extra != null) return extra;
            int gen = generation;
            extra = queryExtraApps(app.getPackageManager());
            // 問い合わせ中にアプリが変わっていたら、古いかもしれないのでキャッシュしない
            if (!disableCache && gen == generation) {
                cachedExtra = extra;
                // 確認と書き込みの間に変更があった場合に備えて、書き込んでからもう一度確かめる。
                // 受信機は generation を増やしてから null を書くので、この順番なら古い一覧は残らない。
                if (gen != generation) cachedExtra = null;
            }
            return extra;
        }
    }

    private static String[] queryExtraApps(PackageManager pm) {
        Intent launcher = new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER);
        Set<String> pkgs = new LinkedHashSet<>();
        for (ResolveInfo ri : pm.queryIntentActivities(launcher, PackageManager.MATCH_ALL)) {
            if (ri.activityInfo == null) continue;
            // プリインストールのシステムアプリ（Play ストアなど）は足さない。
            // システムがクローン側にも自動で入れるものがあり、足すと
            // 元々出ないようになっていたそれらがランチャーや設定に出てしまう。
            ApplicationInfo ai = ri.activityInfo.applicationInfo;
            if (ai != null && (ai.flags & ApplicationInfo.FLAG_SYSTEM) != 0) continue;
            // 設定アプリ自体は足さない（元の一覧に入っていればそのまま残す）。
            // 通常はシステムアプリなので上で除かれるが、念のため名前でも除く。
            if (SETTINGS.equals(ri.activityInfo.packageName)) continue;
            pkgs.add(ri.activityInfo.packageName);
        }
        return pkgs.toArray(new String[0]);
    }

    /**
     * アプリの追加・削除・変更でキャッシュを捨てる。
     * Android 14 以降はバックグラウンドのプロセスへの配信が遅れることがあり、
     * 復帰直後のわずかな間だけ古い一覧が使われる場合がある（実害はほぼない）。
     */
    private static void registerPackageReceiver(Context context) {
        IntentFilter filter = new IntentFilter();
        filter.addAction(Intent.ACTION_PACKAGE_ADDED);
        filter.addAction(Intent.ACTION_PACKAGE_REMOVED);
        filter.addAction(Intent.ACTION_PACKAGE_CHANGED);
        // 更新時は EXTRA_REPLACING 付きの ADDED も届くので ACTION_PACKAGE_REPLACED は要らない
        filter.addDataScheme("package");
        BroadcastReceiver receiver = new BroadcastReceiver() {
            @Override
            public void onReceive(Context c, Intent intent) {
                generation++; // 書き込むのはメインスレッドだけなので ++ で足りる
                cachedExtra = null;
            }
        };
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                // パッケージの変更はシステムからのブロードキャストなので NOT_EXPORTED でも届く。
                // ほかのアプリからは受け取る必要がないので公開しない。
                context.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED);
            } else {
                context.registerReceiver(receiver, filter);
            }
        } catch (Throwable t) {
            // 登録できなければキャッシュを使わない（毎回問い合わせる）
            XposedBridge.log(TAG + "failed to register package receiver; cache disabled");
            XposedBridge.log(t);
            disableCache = true;
        }
    }
}
