package net.typeblog.shelter.ui;

import android.app.Activity;
import android.content.ContentResolver;
import android.content.Intent;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.RemoteException;
import android.provider.DocumentsContract;
import android.view.Menu;
import android.view.MenuItem;
import android.view.View;
import android.view.ViewGroup;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.ListView;
import android.widget.TextView;
import android.widget.Toast;

import androidx.activity.EdgeToEdge;
import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.appcompat.app.AlertDialog;
import androidx.appcompat.app.AppCompatActivity;
import androidx.core.graphics.Insets;
import androidx.core.view.ViewCompat;
import androidx.core.view.WindowInsetsCompat;

import net.typeblog.shelter.R;
import net.typeblog.shelter.services.IAppInstallCallback;
import net.typeblog.shelter.services.IGetAppsCallback;
import net.typeblog.shelter.services.IShelterService;
import net.typeblog.shelter.util.AppSet;
import net.typeblog.shelter.util.ApplicationInfoWrapper;
import net.typeblog.shelter.util.LocalStorageManager;
import net.typeblog.shelter.util.UriForwardProxy;
import net.typeblog.shelter.util.Utility;

import org.json.JSONException;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

// A list of apps to be installed into the work profile one after another.
// Each of them comes from the main profile, else from a folder with APKs,
// else the user is sent to its page in the Play Store of the work profile.
public class AppSetActivity extends AppCompatActivity {
    private static final int MAX_FILE = 1 << 20;
    // DummyActivity is a singleTask activity that finishes right after it has reported a result.
    // Another request sent too early would be delivered to the finishing one, and get lost.
    private static final long PAUSE_MS = 700;

    private enum State {INSTALLED, FROM_MAIN, FROM_FOLDER, FROM_STORE}

    private static class Item {
        String packageName;
        String label;
        State state;
    }

    private final ActivityResultLauncher<Uri> mSelectFolder =
            registerForActivityResult(new ActivityResultContracts.OpenDocumentTree(), this::onFolderSelected);
    private final ActivityResultLauncher<String> mSaveFile =
            registerForActivityResult(new ActivityResultContracts.CreateDocument("application/json"), this::onSaveFile);
    private final ActivityResultLauncher<String[]> mLoadFile =
            registerForActivityResult(new ActivityResultContracts.OpenDocument(), this::onLoadFile);

    private final Handler mHandler = new Handler(Looper.getMainLooper());
    private IShelterService mServiceMain = null;
    private IShelterService mServiceWork = null;

    // Apps chosen by the user
    private Map<String, String> mSet = null;
    // What is there in both profiles. null = not loaded yet
    private Map<String, ApplicationInfoWrapper> mMainApps = null;
    private Map<String, ApplicationInfoWrapper> mWorkApps = null;
    // APKs in the folder. null = still being read
    private Map<String, Uri> mFolderApks = null;
    private Map<String, String> mFolderLabels = new HashMap<>();
    private int mFolderUnreadable = 0;
    private int mFolderScan = 0;

    private final ArrayDeque<String> mQueue = new ArrayDeque<>();
    private String mInstalling = null;
    private boolean mRunning = false;
    private boolean mResumed = false;
    private final Set<String> mFailed = new HashSet<>();

    // Android kills Shelter in the work profile when the user allows it to install apps, which is
    // asked for by the first installation. The screen is then opened again, and has to go on.
    // Holds the apps not to be tried again; null = nothing to continue.
    private static Set<String> sContinueWithout = null;
    // Only once for each press of the button, so that this can never go on forever
    private boolean mContinued = false;

    private ArrayAdapter<Item> mAdapter = null;
    private TextView mStatus = null;
    private Button mInstallButton = null;
    private Button mChooseButton = null;
    private Button mFolderButton = null;

    private final Runnable mNext = this::installNext;

    @Override
    protected void onCreate(@Nullable Bundle savedInstanceState) {
        EdgeToEdge.enable(this);
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_app_set);
        setSupportActionBar(findViewById(R.id.app_set_toolbar));
        getSupportActionBar().setDisplayHomeAsUpEnabled(true);
        View content = findViewById(R.id.app_set_content);
        ViewCompat.setOnApplyWindowInsetsListener(content, (v, windowInsets) -> {
            Insets insets = windowInsets.getInsets(WindowInsetsCompat.Type.systemBars());
            v.setPadding(insets.left, 0, insets.right, insets.bottom);
            return WindowInsetsCompat.CONSUMED;
        });

        Bundle extras = getIntent().getBundleExtra("extras");
        if (extras != null) {
            mServiceMain = IShelterService.Stub.asInterface(extras.getBinder("main_service"));
            mServiceWork = IShelterService.Stub.asInterface(extras.getBinder("profile_service"));
        }
        mSet = AppSet.load();

        mStatus = findViewById(R.id.app_set_status);
        mInstallButton = findViewById(R.id.app_set_install);
        mChooseButton = findViewById(R.id.app_set_choose);
        mFolderButton = findViewById(R.id.app_set_folder);
        mInstallButton.setOnClickListener((v) -> {
            if (mRunning) stopInstalling();
            else startInstalling();
        });
        mChooseButton.setOnClickListener((v) -> chooseApps());
        mFolderButton.setOnClickListener((v) -> mSelectFolder.launch(null));

        mAdapter = new ArrayAdapter<Item>(this, android.R.layout.simple_list_item_2, android.R.id.text1) {
            @NonNull
            @Override
            public View getView(int position, @Nullable View convertView, @NonNull ViewGroup parent) {
                View view = super.getView(position, convertView, parent);
                Item item = getItem(position);
                ((TextView) view.findViewById(android.R.id.text1)).setText(item.label);
                ((TextView) view.findViewById(android.R.id.text2)).setText(describe(item));
                return view;
            }
        };
        ListView list = findViewById(R.id.app_set_list);
        list.setAdapter(mAdapter);
        list.setOnItemClickListener((parent, view, position, id) -> {
            Item item = mAdapter.getItem(position);
            if (!mRunning && item.state == State.FROM_STORE) openStore(item.packageName);
        });

        scanFolder();
    }

    @Override
    protected void onResume() {
        super.onResume();
        mResumed = true;
        if (!servicesAlive()) {
            // The services go away when we stay in background for long.
            // The main activity is the one that knows how to bring them back.
            if (mRunning && !mContinued) sContinueWithout = new HashSet<>(mFailed);
            MainActivity.sOpenAppSet = true;
            startActivity(new Intent(this, MainActivity.class));
            finish();
            return;
        }
        if (mRunning && mInstalling == null) scheduleNext();
        else if (!mRunning) loadApps();
    }

    @Override
    protected void onPause() {
        super.onPause();
        mResumed = false;
        mHandler.removeCallbacks(mNext);
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        mHandler.removeCallbacksAndMessages(null);
    }

    @Override
    public boolean onSupportNavigateUp() {
        finish();
        return true;
    }

    @Override
    public boolean onCreateOptionsMenu(Menu menu) {
        getMenuInflater().inflate(R.menu.app_set_menu, menu);
        return true;
    }

    @Override
    public boolean onOptionsItemSelected(@NonNull MenuItem item) {
        int id = item.getItemId();
        if (id == R.id.app_set_menu_save) {
            if (!mRunning) mSaveFile.launch("shelter-apps.json");
            return true;
        } else if (id == R.id.app_set_menu_load) {
            // Not only JSON: file managers often do not know the type
            if (!mRunning) mLoadFile.launch(new String[]{"*/*"});
            return true;
        }
        return super.onOptionsItemSelected(item);
    }

    private boolean servicesAlive() {
        try {
            mServiceMain.ping();
            mServiceWork.ping();
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    // ---- What is where ----

    private void loadApps() {
        try {
            mServiceMain.getApps(new IGetAppsCallback.Stub() {
                @Override
                public void callback(List<ApplicationInfoWrapper> apps) {
                    runOnUiThread(() -> {
                        mMainApps = byName(apps);
                        refresh();
                    });
                }
            }, false);
            mServiceWork.getApps(new IGetAppsCallback.Stub() {
                @Override
                public void callback(List<ApplicationInfoWrapper> apps) {
                    runOnUiThread(() -> {
                        mWorkApps = byName(apps);
                        refresh();
                    });
                }
            }, false);
        } catch (RemoteException e) {
            finish();
        }
    }

    private static Map<String, ApplicationInfoWrapper> byName(List<ApplicationInfoWrapper> apps) {
        Map<String, ApplicationInfoWrapper> map = new HashMap<>();
        for (ApplicationInfoWrapper app : apps) map.put(app.getPackageName(), app);
        return map;
    }

    private static boolean isInstalled(@Nullable ApplicationInfoWrapper app) {
        return app != null && (app.getInfo().flags & ApplicationInfo.FLAG_INSTALLED) != 0;
    }

    private boolean isInWorkProfile(String packageName) {
        ApplicationInfoWrapper app = mWorkApps.get(packageName);
        // A system app can not be uninstalled from the profile, Shelter hides it instead.
        // Frozen apps are hidden too, but those are there.
        if (app != null && app.isHidden() && app.isSystem()) {
            return LocalStorageManager.getInstance().stringListContains(
                    LocalStorageManager.PREF_AUTO_FREEZE_LIST_WORK_PROFILE, packageName);
        }
        return isInstalled(app) || (app != null && app.isHidden());
    }

    private boolean loaded() {
        return mMainApps != null && mWorkApps != null && mFolderApks != null;
    }

    private State stateOf(String packageName) {
        if (isInWorkProfile(packageName)) return State.INSTALLED;
        if (isInstalled(mMainApps.get(packageName))) return State.FROM_MAIN;
        if (mFolderApks.containsKey(packageName)) return State.FROM_FOLDER;
        return State.FROM_STORE;
    }

    // Chosen apps, and all those in the folder
    private Map<String, String> wanted() {
        Map<String, String> all = new LinkedHashMap<>(mSet);
        for (String name : mFolderApks.keySet()) all.putIfAbsent(name, mFolderLabels.get(name));
        return all;
    }

    private void refresh() {
        boolean ready = loaded();
        mChooseButton.setEnabled(ready && !mRunning);
        mFolderButton.setEnabled(!mRunning);
        mInstallButton.setText(mRunning ? R.string.app_set_stop : R.string.app_set_install);
        if (!ready) {
            mInstallButton.setEnabled(false);
            mStatus.setText(R.string.app_set_loading);
            return;
        }

        List<Item> items = new ArrayList<>();
        int installed = 0, installable = 0, store = 0;
        for (Map.Entry<String, String> app : wanted().entrySet()) {
            Item item = new Item();
            item.packageName = app.getKey();
            item.label = app.getValue();
            item.state = stateOf(item.packageName);
            if (item.state == State.INSTALLED) installed++;
            else if (item.state == State.FROM_STORE) store++;
            else installable++;
            items.add(item);
        }
        items.sort(Comparator.comparing((Item it) -> it.label, String.CASE_INSENSITIVE_ORDER));
        mAdapter.clear();
        mAdapter.addAll(items);

        String status;
        if (items.isEmpty()) status = getString(R.string.app_set_empty);
        else status = getString(R.string.app_set_summary, items.size(), installed, installable, store);
        if (mFolderUnreadable > 0) status += "\n" + getString(R.string.app_set_unreadable, mFolderUnreadable);
        mStatus.setText(status);
        mInstallButton.setEnabled(mRunning || installable > 0);

        if (sContinueWithout != null && !mRunning) {
            mFailed.addAll(sContinueWithout);
            sContinueWithout = null;
            mContinued = true;
            fillQueue();
            refresh();
            if (mResumed) scheduleNext();
        }
    }

    private String describe(Item item) {
        if (item.packageName.equals(mInstalling)) return getString(R.string.app_set_state_installing);
        if (item.state != State.INSTALLED && mFailed.contains(item.packageName))
            return getString(R.string.app_set_state_failed);
        switch (item.state) {
            case INSTALLED:
                return getString(R.string.app_set_state_installed);
            case FROM_MAIN:
                return getString(R.string.app_set_state_main);
            case FROM_FOLDER:
                return getString(R.string.app_set_state_folder);
            default:
                return getString(R.string.app_set_state_store);
        }
    }

    // ---- Choosing ----

    private void chooseApps() {
        Map<String, String> all = new HashMap<>(mSet);
        for (Map<String, ApplicationInfoWrapper> apps : Arrays.asList(mMainApps, mWorkApps)) {
            for (ApplicationInfoWrapper app : apps.values()) all.put(app.getPackageName(), app.getLabel());
        }
        List<String> names = new ArrayList<>(all.keySet());
        Collections.sort(names, Comparator.comparing(all::get, String.CASE_INSENSITIVE_ORDER));
        String[] labels = new String[names.size()];
        boolean[] checked = new boolean[names.size()];
        for (int i = 0; i < labels.length; i++) {
            labels[i] = all.get(names.get(i));
            checked[i] = mSet.containsKey(names.get(i));
        }
        new AlertDialog.Builder(this)
                .setTitle(R.string.app_set_choose)
                .setMultiChoiceItems(labels, checked, (dialog, which, isChecked) -> checked[which] = isChecked)
                .setNegativeButton(android.R.string.cancel, null)
                .setPositiveButton(android.R.string.ok, (dialog, which) -> {
                    Map<String, String> chosen = new LinkedHashMap<>();
                    for (int i = 0; i < labels.length; i++) {
                        if (checked[i]) chosen.put(names.get(i), labels[i]);
                    }
                    mSet = chosen;
                    AppSet.save(mSet);
                    mFailed.clear();
                    refresh();
                })
                .show();
    }

    private void onSaveFile(Uri uri) {
        if (uri == null) return;
        try (OutputStream out = getContentResolver().openOutputStream(uri, "wt")) {
            out.write(AppSet.format(mSet).getBytes(StandardCharsets.UTF_8));
            Toast.makeText(this, R.string.app_set_saved, Toast.LENGTH_SHORT).show();
        } catch (IOException | RuntimeException e) {
            Toast.makeText(this, R.string.app_set_file_error, Toast.LENGTH_LONG).show();
        }
    }

    private void onLoadFile(Uri uri) {
        if (uri == null) return;
        try (InputStream in = getContentResolver().openInputStream(uri)) {
            ByteArrayOutputStream data = new ByteArrayOutputStream();
            byte[] buffer = new byte[8192];
            for (int n; (n = in.read(buffer)) >= 0; ) {
                data.write(buffer, 0, n);
                if (data.size() > MAX_FILE) throw new IOException("Too large");
            }
            // Add to what is already chosen
            mSet.putAll(AppSet.parse(new String(data.toByteArray(), StandardCharsets.UTF_8)));
            AppSet.save(mSet);
            mFailed.clear();
            refresh();
        } catch (IOException | JSONException | RuntimeException e) {
            Toast.makeText(this, R.string.app_set_file_error, Toast.LENGTH_LONG).show();
        }
    }

    // ---- The folder with APKs ----

    private void onFolderSelected(Uri uri) {
        if (uri == null) return;
        ContentResolver resolver = getContentResolver();
        String old = LocalStorageManager.getInstance().getString(LocalStorageManager.PREF_APP_SET_FOLDER);
        if (old != null && !old.equals(uri.toString())) {
            try {
                resolver.releasePersistableUriPermission(Uri.parse(old), Intent.FLAG_GRANT_READ_URI_PERMISSION);
            } catch (SecurityException e) {
                // It was gone already
            }
        }
        resolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION);
        LocalStorageManager.getInstance().setString(LocalStorageManager.PREF_APP_SET_FOLDER, uri.toString());
        mFailed.clear();
        scanFolder();
    }

    private void scanFolder() {
        String folder = LocalStorageManager.getInstance().getString(LocalStorageManager.PREF_APP_SET_FOLDER);
        mFolderApks = null;
        refresh();
        final int scan = ++mFolderScan;
        new Thread(() -> {
            Map<String, Uri> apks = new HashMap<>();
            Map<String, String> labels = new HashMap<>();
            int unreadable = folder == null ? 0 : readFolder(Uri.parse(folder), apks, labels);
            mHandler.post(() -> {
                // Another folder might have been selected in the meantime
                if (scan != mFolderScan) return;
                mFolderApks = apks;
                mFolderLabels = labels;
                mFolderUnreadable = unreadable;
                refresh();
            });
        }).start();
    }

    // Returns the number of APKs that could not be read
    private int readFolder(Uri tree, Map<String, Uri> apks, Map<String, String> labels) {
        int unreadable = 0;
        Map<String, Integer> versions = new HashMap<>();
        try (Cursor cursor = getContentResolver().query(
                DocumentsContract.buildChildDocumentsUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree)),
                new String[]{DocumentsContract.Document.COLUMN_DOCUMENT_ID, DocumentsContract.Document.COLUMN_DISPLAY_NAME},
                null, null, null)) {
            while (cursor != null && cursor.moveToNext()) {
                String name = cursor.getString(1);
                if (name == null || !name.toLowerCase().endsWith(".apk")) continue;
                Uri uri = DocumentsContract.buildDocumentUriUsingTree(tree, cursor.getString(0));
                PackageInfo info = readApk(uri);
                if (info == null) {
                    unreadable++;
                    continue;
                }
                // Of several versions, take the newest
                Integer other = versions.get(info.packageName);
                if (other != null && other >= info.versionCode) continue;
                versions.put(info.packageName, info.versionCode);
                apks.put(info.packageName, uri);
                labels.put(info.packageName, String.valueOf(info.applicationInfo.nonLocalizedLabel));
            }
        } catch (RuntimeException e) {
            // The folder has been deleted, or we have lost access to it
            unreadable++;
        }
        apks.remove(getPackageName());
        return unreadable;
    }

    // PackageManager only takes a path, so a temporary copy is needed
    @Nullable
    private PackageInfo readApk(Uri uri) {
        File copy = null;
        try {
            copy = File.createTempFile("set", ".apk", getCacheDir());
            try (InputStream in = getContentResolver().openInputStream(uri);
                 OutputStream out = new FileOutputStream(copy)) {
                Utility.pipe(in, out);
            }
            PackageManager pm = getPackageManager();
            PackageInfo info = pm.getPackageArchiveInfo(copy.getPath(), 0);
            if (info == null || info.applicationInfo == null) return null;
            info.applicationInfo.sourceDir = copy.getPath();
            info.applicationInfo.publicSourceDir = copy.getPath();
            info.applicationInfo.nonLocalizedLabel = pm.getApplicationLabel(info.applicationInfo).toString();
            return info;
        } catch (IOException | RuntimeException e) {
            return null;
        } finally {
            if (copy != null) copy.delete();
        }
    }

    // ---- Installing ----

    private void startInstalling() {
        mFailed.clear();
        mContinued = false;
        fillQueue();
        installNext();
    }

    private void fillQueue() {
        mQueue.clear();
        for (int i = 0; i < mAdapter.getCount(); i++) {
            Item item = mAdapter.getItem(i);
            if ((item.state == State.FROM_MAIN || item.state == State.FROM_FOLDER)
                    && !mFailed.contains(item.packageName)) mQueue.add(item.packageName);
        }
        mRunning = true;
    }

    private void stopInstalling() {
        mQueue.clear();
        mRunning = false;
        mInstalling = null;
        mHandler.removeCallbacks(mNext);
        loadApps();
    }

    private void scheduleNext() {
        mHandler.removeCallbacks(mNext);
        mHandler.postDelayed(mNext, PAUSE_MS);
    }

    private void installNext() {
        if (!mRunning || mInstalling != null) return;
        String packageName = mQueue.poll();
        if (packageName == null) {
            stopInstalling();
            Toast.makeText(this, mFailed.isEmpty() ? R.string.app_set_done : R.string.app_set_done_partly,
                    Toast.LENGTH_LONG).show();
            return;
        }

        mInstalling = packageName;
        refresh();
        IAppInstallCallback callback = new IAppInstallCallback.Stub() {
            @Override
            public void callback(int result) {
                runOnUiThread(() -> onInstalled(packageName, result == Activity.RESULT_OK));
            }
        };
        try {
            if (stateOf(packageName) == State.FROM_MAIN) {
                mServiceWork.installApp(mMainApps.get(packageName), callback);
            } else {
                mServiceWork.installApk(new UriForwardProxy(getApplicationContext(), mFolderApks.get(packageName)), callback);
            }
        } catch (RemoteException | RuntimeException e) {
            onInstalled(packageName, false);
        }
    }

    private void onInstalled(String packageName, boolean success) {
        if (!packageName.equals(mInstalling)) return;
        mInstalling = null;
        if (!success) mFailed.add(packageName);
        refresh();
        // Otherwise onResume() goes on
        if (mResumed) scheduleNext();
    }

    private void openStore(String packageName) {
        Intent intent = new Intent(DummyActivity.OPEN_STORE_PAGE);
        try {
            Utility.transferIntentToProfile(this, intent);
        } catch (IllegalStateException e) {
            Toast.makeText(this, R.string.work_profile_not_found, Toast.LENGTH_LONG).show();
            return;
        }
        intent.putExtra("package", packageName);
        startActivity(intent);
    }
}
