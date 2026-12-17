package com.pyu.koremd;

import android.Manifest;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageManager;
import android.location.LocationManager;
import android.net.NetworkInfo;
import android.net.wifi.WpsInfo;
import android.net.wifi.p2p.WifiP2pConfig;
import android.net.wifi.p2p.WifiP2pDevice;
import android.net.wifi.p2p.WifiP2pDeviceList;
import android.net.wifi.p2p.WifiP2pInfo;
import android.net.wifi.p2p.WifiP2pManager;
import android.net.wifi.p2p.nsd.WifiP2pDnsSdServiceInfo;
import android.net.wifi.p2p.nsd.WifiP2pDnsSdServiceRequest;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;

import androidx.annotation.NonNull;

import com.getcapacitor.JSObject;
import com.getcapacitor.Plugin;
import com.getcapacitor.PluginCall;
import com.getcapacitor.PermissionState;
import com.getcapacitor.PluginMethod;
import com.getcapacitor.annotation.CapacitorPlugin;
import com.getcapacitor.annotation.PermissionCallback;
import com.getcapacitor.annotation.Permission;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;

@CapacitorPlugin(
    name = "WifiDirect",
    permissions = {
        @Permission(
            alias = "location",
            strings = {
                Manifest.permission.ACCESS_FINE_LOCATION,
                Manifest.permission.ACCESS_COARSE_LOCATION
            }
        ),
        @Permission(
            alias = "nearbyDevices",
            strings = {
                "android.permission.NEARBY_WIFI_DEVICES"
            }
        )
    }
)
public class WifiDirectPlugin extends Plugin {
    
    private static final String TAG = "WifiDirectPlugin";
    private static final int FILE_TRANSFER_PORT = 8988;
    // Wire format: 256-byte NUL-padded UTF-8 file name, 8-byte big-endian size, body.
    private static final int FILE_NAME_HEADER_BYTES = 256;
    // Markdown documents are small; cap transfers so a peer cannot exhaust storage or memory.
    private static final long MAX_FILE_SIZE_BYTES = 10L * 1024 * 1024;
    private static final int CLIENT_SOCKET_TIMEOUT_MS = 30000;
    
    private WifiP2pManager manager;
    private WifiP2pManager.Channel channel;
    private BroadcastReceiver receiver;
    private IntentFilter intentFilter;
    
    private final List<WifiP2pDevice> peers = new ArrayList<>();
    private WifiP2pInfo connectionInfo;
    private volatile boolean isGroupOwner = false;
    private volatile String groupOwnerAddress = null;
    
    private ServerSocket serverSocket;
    private Thread serverThread;
    private final AtomicBoolean isServerRunning = new AtomicBoolean(false);
    private final AtomicBoolean isServerStarting = new AtomicBoolean(false);  // 🔧 追加: 起動中フラグ
    private final Object serverLock = new Object();  // 🔧 追加: スレッドセーフ用ロック
    
    @Override
    public void load() {
        super.load();
        
        // IntentFilterの初期化
        intentFilter = new IntentFilter();
        intentFilter.addAction(WifiP2pManager.WIFI_P2P_STATE_CHANGED_ACTION);
        intentFilter.addAction(WifiP2pManager.WIFI_P2P_PEERS_CHANGED_ACTION);
        intentFilter.addAction(WifiP2pManager.WIFI_P2P_CONNECTION_CHANGED_ACTION);
        intentFilter.addAction(WifiP2pManager.WIFI_P2P_THIS_DEVICE_CHANGED_ACTION);
        intentFilter.addAction(WifiP2pManager.WIFI_P2P_DISCOVERY_CHANGED_ACTION);
        
        nativeLog("d", "WifiDirectPlugin loaded");
    }
    
    @PluginMethod
    public void initialize(PluginCall call) {
        Context context = getContext();

        // Repeated sharing sessions call initialize() again; release the previous
        // receiver and channel so events are not delivered more than once.
        unregisterReceiverQuietly();
        if (channel != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
            channel.close();
        }
        channel = null;

        manager = (WifiP2pManager) context.getSystemService(Context.WIFI_P2P_SERVICE);
        if (manager == null) {
            call.reject("Wi-Fi Direct is not supported on this device");
            return;
        }
        channel = manager.initialize(context, context.getMainLooper(), null);
        
        // 既存の接続をクリーンアップ
        if (manager != null && channel != null) {
            nativeLog("d", "🧹 Cleaning up any existing Wi-Fi Direct connections...");
            
            // サーバーを停止
            stopFileServerInternal();
            
            // 状態をリセット
            connectionInfo = null;
            isGroupOwner = false;
            groupOwnerAddress = null;
            isServerRunning.set(false);
            isServerStarting.set(false);  // 🔧 起動中フラグもリセット
            
            // 既存の接続キャンセル → ピア検索停止 → グループ削除 を順番に実行する。
            // 同時に投げると後の要求が BUSY で失敗し、古いグループが残ることがある。
            cleanUpSequentially(() -> {
                // クリーンアップ完了後に少し待機してから初期化を完了
                nativeLog("d", "⏳ Waiting 1 second for cleanup to settle...");
                new Handler(Looper.getMainLooper()).postDelayed(() -> completeInitialization(call), 1000);
            });
            return;
        }
        
        completeInitialization(call);
    }

    private void cleanUpSequentially(Runnable done) {
        manager.cancelConnect(channel, new WifiP2pManager.ActionListener() {
            @Override
            public void onSuccess() {
                nativeLog("d", "✅ Cancelled any pending connections");
                stopDiscoveryForCleanup(done);
            }

            @Override
            public void onFailure(int reason) {
                nativeLog("d", "ℹ️ No pending connection to cancel");
                stopDiscoveryForCleanup(done);
            }
        });
    }

    private void stopDiscoveryForCleanup(Runnable done) {
        manager.stopPeerDiscovery(channel, new WifiP2pManager.ActionListener() {
            @Override
            public void onSuccess() {
                nativeLog("d", "✅ Peer discovery stopped");
                removeGroupForCleanup(done);
            }

            @Override
            public void onFailure(int reason) {
                nativeLog("d", "ℹ️ No peer discovery to stop: " + getErrorMessage(reason));
                removeGroupForCleanup(done);
            }
        });
    }

    private void removeGroupForCleanup(Runnable done) {
        manager.removeGroup(channel, new WifiP2pManager.ActionListener() {
            @Override
            public void onSuccess() {
                nativeLog("d", "✅ Existing group removed");
                done.run();
            }

            @Override
            public void onFailure(int reason) {
                nativeLog("d", "ℹ️ No existing group to remove: " + getErrorMessage(reason));
                done.run();
            }
        });
    }

    // 初期化完了処理を分離
    private void completeInitialization(PluginCall call) {
        intentFilter = new IntentFilter();
        intentFilter.addAction(WifiP2pManager.WIFI_P2P_STATE_CHANGED_ACTION);
        intentFilter.addAction(WifiP2pManager.WIFI_P2P_PEERS_CHANGED_ACTION);
        intentFilter.addAction(WifiP2pManager.WIFI_P2P_CONNECTION_CHANGED_ACTION);
        intentFilter.addAction(WifiP2pManager.WIFI_P2P_THIS_DEVICE_CHANGED_ACTION);
        intentFilter.addAction(WifiP2pManager.WIFI_P2P_DISCOVERY_CHANGED_ACTION);
        
        registerReceiver();
        
        // 権限チェック
        checkPermissions(call);
    }
    
    /**
     * Requests the runtime permission Wi-Fi Direct needs on this Android version:
     * NEARBY_WIFI_DEVICES on Android 13+, fine location on Android 12 and below.
     */
    @PluginMethod
    public void ensurePermissions(PluginCall call) {
        String alias = getRequiredPermissionAlias();
        if (getPermissionState(alias) == PermissionState.GRANTED) {
            resolvePermissionResult(call, alias);
            return;
        }
        requestPermissionForAlias(alias, call, "ensurePermissionsCallback");
    }

    @PermissionCallback
    private void ensurePermissionsCallback(PluginCall call) {
        resolvePermissionResult(call, getRequiredPermissionAlias());
    }

    private String getRequiredPermissionAlias() {
        return Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU ? "nearbyDevices" : "location";
    }

    private void resolvePermissionResult(PluginCall call, String alias) {
        JSObject result = new JSObject();
        result.put("granted", getPermissionState(alias) == PermissionState.GRANTED);
        result.put("permission", alias);
        call.resolve(result);
    }

    private void verifyRequiredPermissions(PluginCall call) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            // Android 13+
            if (getContext().checkSelfPermission(Manifest.permission.NEARBY_WIFI_DEVICES)
                    != android.content.pm.PackageManager.PERMISSION_GRANTED) {
                nativeLog("w", "NEARBY_WIFI_DEVICES permission not granted");
                call.reject("NEARBY_WIFI_DEVICES permission required");
                return;
            }
        } else {
            // Android 12以下
            if (getContext().checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION)
                    != android.content.pm.PackageManager.PERMISSION_GRANTED) {
                nativeLog("w", "ACCESS_FINE_LOCATION permission not granted");
                call.reject("ACCESS_FINE_LOCATION permission required");
                return;
            }
        }
        
        // 権限OK
        nativeLog("d", "All required permissions granted");
        JSObject result = new JSObject();
        result.put("success", true);
        result.put("permissionsGranted", true);
        call.resolve(result);
    }
    
    @PluginMethod
    public void discoverPeers(PluginCall call) {
        if (manager == null || channel == null) {
            call.reject("Wi-Fi Direct not initialized");
            return;
        }
        
        // Android 12以下の場合、位置情報サービスが有効か確認
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
            LocationManager locationManager = (LocationManager) getContext().getSystemService(Context.LOCATION_SERVICE);
            boolean isLocationEnabled = locationManager != null && 
                (locationManager.isProviderEnabled(LocationManager.GPS_PROVIDER) || 
                 locationManager.isProviderEnabled(LocationManager.NETWORK_PROVIDER));
            
            if (!isLocationEnabled) {
                nativeLog("e", "Location services are disabled");
                call.reject("位置情報サービスを有効にしてください");
                return;
            }
        }
        
        nativeLog("d", "Starting peer discovery...");
        
        manager.discoverPeers(channel, new WifiP2pManager.ActionListener() {
            @Override
            public void onSuccess() {
                nativeLog("d", "Peer discovery started successfully");
                JSObject result = new JSObject();
                result.put("success", true);
                call.resolve(result);
            }
            
            @Override
            public void onFailure(int reason) {
                String errorMsg = getErrorMessage(reason);
                nativeLog("e", "Peer discovery failed: " + errorMsg + " (reason code: " + reason + ")");
                call.reject("Peer discovery failed: " + errorMsg);
            }
        });
    }
    
    @PluginMethod
    public void stopPeerDiscovery(PluginCall call) {
        if (manager == null || channel == null) {
            call.reject("Wi-Fi Direct not initialized");
            return;
        }
        
        manager.stopPeerDiscovery(channel, new WifiP2pManager.ActionListener() {
            @Override
            public void onSuccess() {
                nativeLog("d", "Peer discovery stopped");
                JSObject result = new JSObject();
                result.put("success", true);
                call.resolve(result);
            }
            
            @Override
            public void onFailure(int reason) {
                call.reject("Failed to stop discovery: " + getErrorMessage(reason));
            }
        });
    }
    
    @PluginMethod
    public void connectToPeer(PluginCall call) {
        String deviceAddress = call.getString("deviceAddress");
        Integer groupOwnerIntent = call.getInt("groupOwnerIntent", -1);
        
        if (deviceAddress == null || deviceAddress.isEmpty()) {
            call.reject("Device address is required");
            return;
        }
        
        if (manager == null || channel == null) {
            call.reject("Wi-Fi Direct not initialized");
            return;
        }
        
        nativeLog("d", "🔄 Attempting to connect to " + deviceAddress + " with groupOwnerIntent=" + groupOwnerIntent);
        
        // 既存の接続をキャンセル
        manager.cancelConnect(channel, new WifiP2pManager.ActionListener() {
            @Override
            public void onSuccess() {
                nativeLog("d", "✅ Previous connection cancelled successfully");
                // ⚠️ ピア検索を停止しない！
                // ピア検索を継続したまま接続する（接続確立後にシステムが自動停止）
                nativeLog("d", "⚠️ Skipping peer discovery stop - connecting directly");
                proceedWithConnection(call, deviceAddress, groupOwnerIntent);
            }
            
            @Override
            public void onFailure(int reason) {
                nativeLog("d", "ℹ️ No previous connection to cancel (this is normal)");
                // ⚠️ ピア検索を停止しない！
                nativeLog("d", "⚠️ Skipping peer discovery stop - connecting directly");
                proceedWithConnection(call, deviceAddress, groupOwnerIntent);
            }
        });
    }
    
    private void proceedWithConnection(PluginCall call, String deviceAddress, int groupOwnerIntent) {
        nativeLog("d", "⏳ Waiting 200ms after cancelConnect...");
        // ⏰ cancelConnect の後、短い遅延を追加
        new Handler(Looper.getMainLooper()).postDelayed(() -> {
            nativeLog("d", "🔒 Checking permissions...");
            // 🔒 実行時権限チェック
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                // Android 13+
                if (getContext().checkSelfPermission("android.permission.NEARBY_WIFI_DEVICES")
                        != PackageManager.PERMISSION_GRANTED) {
                    nativeLog("e", "❌ NEARBY_WIFI_DEVICES permission not granted");
                    call.reject("付近のデバイス権限が必要です。設定 → アプリ → KoreMD → 権限");
                    return;
                }
                nativeLog("d", "✅ NEARBY_WIFI_DEVICES permission granted");
            } else {
                // Android 12以下
                if (getContext().checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION)
                        != PackageManager.PERMISSION_GRANTED) {
                    nativeLog("e", "❌ ACCESS_FINE_LOCATION permission not granted");
                    call.reject("位置情報権限が必要です。設定 → アプリ → KoreMD → 権限");
                    return;
                }
                nativeLog("d", "✅ ACCESS_FINE_LOCATION permission granted");
                
                // 位置情報サービスのチェック
                LocationManager locationManager = (LocationManager) getContext().getSystemService(Context.LOCATION_SERVICE);
                if (locationManager != null) {
                    boolean gpsEnabled = locationManager.isProviderEnabled(LocationManager.GPS_PROVIDER);
                    boolean networkEnabled = locationManager.isProviderEnabled(LocationManager.NETWORK_PROVIDER);
                    
                    nativeLog("d", "Location services - GPS: " + gpsEnabled + ", Network: " + networkEnabled);
                    
                    if (!gpsEnabled && !networkEnabled) {
                        nativeLog("e", "❌ Location services are disabled");
                        call.reject("位置情報サービスを有効にしてください。設定 → 位置情報 → ON");
                        return;
                    }
                    nativeLog("d", "✅ Location services enabled");
                }
            }
            
            WifiP2pConfig config = new WifiP2pConfig();
            config.deviceAddress = deviceAddress;
            config.wps.setup = WpsInfo.PBC;
            config.groupOwnerIntent = groupOwnerIntent;
            
            nativeLog("d", "📡 Sending connection request to " + deviceAddress);
            nativeLog("d", "   Config - groupOwnerIntent: " + groupOwnerIntent + ", wps: " + config.wps.setup);
            
            manager.connect(channel, config, new WifiP2pManager.ActionListener() {
                @Override
                public void onSuccess() {
                    nativeLog("d", "✅ Connection request sent successfully to: " + deviceAddress);
                    nativeLog("d", "⏳ Waiting for user acceptance on the other device...");
                    JSObject result = new JSObject();
                    result.put("success", true);
                    result.put("deviceAddress", deviceAddress);
                    call.resolve(result);
                }
                
                @Override
                public void onFailure(int reason) {
                    String errorMsg = getDetailedErrorMessage(reason);
                    nativeLog("e", "❌ Connection request failed: " + errorMsg + " (code: " + reason + ")");
                    call.reject("Connection failed: " + errorMsg);
                }
            });
        }, 200);  // 200ms待機（cancelConnect後の短い待機）
    }
    
    // より詳細なエラーメッセージを返す
    private String getDetailedErrorMessage(int reason) {
        switch (reason) {
            case WifiP2pManager.ERROR:
                return "Internal error - Wi-Fiと位置情報サービスが有効か確認し、少し待ってから再試行してください";
            case WifiP2pManager.P2P_UNSUPPORTED:
                return "このデバイスはWi-Fi Directに対応していません";
            case WifiP2pManager.BUSY:
                return "システムがビジー状態です - 「共有を停止」して数秒待ってから再試行してください";
            case WifiP2pManager.NO_SERVICE_REQUESTS:
                return "サービスリクエストがありません";
            default:
                return "Unknown error (code: " + reason + ")";
        }
    }
    
    @PluginMethod
    public void disconnect(PluginCall call) {
        if (manager == null || channel == null) {
            call.reject("Wi-Fi Direct not initialized");
            return;
        }
        
        // サーバーを停止
        stopFileServerInternal();
        
        // ピア検索を停止
        manager.stopPeerDiscovery(channel, null);
        
        manager.removeGroup(channel, new WifiP2pManager.ActionListener() {
            @Override
            public void onSuccess() {
                nativeLog("d", "Disconnected successfully");
                connectionInfo = null;
                isGroupOwner = false;
                groupOwnerAddress = null;

                // This callback runs on the main thread, so do not sleep here.
                JSObject result = new JSObject();
                result.put("success", true);
                call.resolve(result);
            }
            
            @Override
            public void onFailure(int reason) {
                // 失敗してもリセット
                connectionInfo = null;
                isGroupOwner = false;
                groupOwnerAddress = null;
                
                call.reject("Disconnect failed: " + getErrorMessage(reason));
            }
        });
    }

    // ✅ NEW: Autonomous Group Owner として起動
    @PluginMethod
    public void createGroup(PluginCall call) {
        if (manager == null || channel == null) {
            call.reject("Wi-Fi Direct not initialized");
            return;
        }
        
        // A group on 5 GHz (Android follows the connected router's channel) is often not
        // found by peers searching 2.4 GHz social channels, so ask for 2.4 GHz first.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            WifiP2pConfig config;
            try {
                config = buildTwoGhzGroupConfig();
            } catch (RuntimeException e) {
                nativeLog("w", "Could not build a 2.4 GHz group config, using the default", e);
                createDefaultGroup(call);
                return;
            }
            nativeLog("d", "🏗️ Creating Autonomous Group Owner on 2.4 GHz...");
            manager.createGroup(channel, config, new WifiP2pManager.ActionListener() {
                @Override
                public void onSuccess() {
                    onGroupCreated(call, "2.4GHz");
                }

                @Override
                public void onFailure(int reason) {
                    nativeLog("w", "⚠️ 2.4 GHz group failed: " + getErrorMessage(reason)
                        + " (reason code: " + reason + "), retrying with the default band");
                    // Let the previous request settle before asking again.
                    new Handler(Looper.getMainLooper()).postDelayed(() -> createDefaultGroup(call), 500);
                }
            });
            return;
        }
        createDefaultGroup(call);
    }

    private void createDefaultGroup(PluginCall call) {
        nativeLog("d", "🏗️ Creating Autonomous Group Owner (default band)...");
        manager.createGroup(channel, new WifiP2pManager.ActionListener() {
            @Override
            public void onSuccess() {
                onGroupCreated(call, "auto");
            }
            
            @Override
            public void onFailure(int reason) {
                String errorMsg = getErrorMessage(reason);
                nativeLog("e", "❌ Failed to create Group Owner: " + errorMsg + " (reason code: " + reason + ")");
                call.reject("Failed to create Group Owner: " + errorMsg);
            }
        });
    }

    private void onGroupCreated(PluginCall call, String band) {
        nativeLog("d", "✅ Autonomous Group Owner created successfully (band: " + band + ")");
        nativeLog("d", "📡 This device is now a Group Owner (Server)");
        nativeLog("d", "⏳ Waiting for other devices to connect...");

        JSObject result = new JSObject();
        result.put("success", true);
        result.put("band", band);
        call.resolve(result);
    }

    @androidx.annotation.RequiresApi(Build.VERSION_CODES.Q)
    private WifiP2pConfig buildTwoGhzGroupConfig() {
        // Android requires "DIRECT-xy" network names; peers still join through the normal
        // Wi-Fi Direct connect flow, so this passphrase is never shown or shared.
        String alphanumeric = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789";
        java.security.SecureRandom random = new java.security.SecureRandom();
        StringBuilder suffix = new StringBuilder();
        for (int i = 0; i < 2; i++) suffix.append(alphanumeric.charAt(random.nextInt(alphanumeric.length())));
        StringBuilder passphrase = new StringBuilder();
        for (int i = 0; i < 16; i++) passphrase.append(alphanumeric.charAt(random.nextInt(alphanumeric.length())));

        return new WifiP2pConfig.Builder()
            .setNetworkName("DIRECT-" + suffix + "-KoreMD")
            .setPassphrase(passphrase.toString())
            .setGroupOperatingBand(WifiP2pConfig.GROUP_OWNER_BAND_2GHZ)
            .build();
    }
    
    // ✅ NEW: グループを削除
    @PluginMethod
    public void removeGroup(PluginCall call) {
        if (manager == null || channel == null) {
            call.reject("Wi-Fi Direct not initialized");
            return;
        }
        
        nativeLog("d", "🗑️ Removing Wi-Fi Direct group...");
        
        manager.removeGroup(channel, new WifiP2pManager.ActionListener() {
            @Override
            public void onSuccess() {
                nativeLog("d", "✅ Group removed successfully");
                
                // 状態をリセット
                connectionInfo = null;
                isGroupOwner = false;
                groupOwnerAddress = null;
                
                JSObject result = new JSObject();
                result.put("success", true);
                call.resolve(result);
            }
            
            @Override
            public void onFailure(int reason) {
                nativeLog("w", "⚠️ Failed to remove group (may not exist): " + getErrorMessage(reason));
                
                // 失敗しても状態をリセット
                connectionInfo = null;
                isGroupOwner = false;
                groupOwnerAddress = null;
                
                // グループが存在しない場合も成功とする
                JSObject result = new JSObject();
                result.put("success", true);
                call.resolve(result);
            }
        });
    }

    @PluginMethod
    public void sendFile(PluginCall call) {
        String filePath = call.getString("filePath");
        String hostAddress = call.getString("hostAddress");
        Integer port = call.getInt("port", FILE_TRANSFER_PORT);
        
        if (filePath == null || filePath.isEmpty()) {
            call.reject("File path is required");
            return;
        }
        
        if (hostAddress == null || hostAddress.isEmpty()) {
            call.reject("Host address is required");
            return;
        }
        
        // 別スレッドでファイル送信
        new Thread(() -> {
            Socket socket = null;
            OutputStream outputStream = null;
            FileInputStream fileInputStream = null;
            
            try {
                File file = new File(filePath);
                
                if (!file.exists()) {
                    call.reject("File not found: " + filePath);
                    return;
                }
                
                long fileSize = file.length();
                if (fileSize > MAX_FILE_SIZE_BYTES) {
                    call.reject("File is too large to send (max " + (MAX_FILE_SIZE_BYTES / (1024 * 1024)) + " MB)");
                    return;
                }
                
                nativeLog("d", "Connecting to " + hostAddress + ":" + port);
                
                socket = new Socket();
                socket.bind(null);
                socket.connect(new InetSocketAddress(hostAddress, port), 10000);
                
                outputStream = socket.getOutputStream();
                fileInputStream = new FileInputStream(file);
                
                // ファイル名を送信（256バイト、NUL埋め）
                byte[] fileNameBytes = file.getName().getBytes(StandardCharsets.UTF_8);
                int nameLength = Math.min(fileNameBytes.length, FILE_NAME_HEADER_BYTES - 1);
                // Do not cut a multi-byte UTF-8 character in half.
                while (nameLength > 0 && nameLength < fileNameBytes.length
                        && (fileNameBytes[nameLength] & 0xC0) == 0x80) {
                    nameLength--;
                }
                byte[] header = new byte[FILE_NAME_HEADER_BYTES];
                System.arraycopy(fileNameBytes, 0, header, 0, nameLength);
                outputStream.write(header);
                
                // ファイルサイズを送信（8バイト、ビッグエンディアン）
                new DataOutputStream(outputStream).writeLong(fileSize);
                
                // ファイルデータを送信
                byte[] buffer = new byte[8192];
                int bytesRead;
                long totalBytes = 0;
                long lastProgressUpdate = 0;
                
                while ((bytesRead = fileInputStream.read(buffer)) != -1) {
                    outputStream.write(buffer, 0, bytesRead);
                    totalBytes += bytesRead;
                    
                    // 進捗通知（100KBごと）
                    if (totalBytes - lastProgressUpdate > 102400) {
                        notifyProgress(totalBytes, fileSize);
                        lastProgressUpdate = totalBytes;
                    }
                }
                
                outputStream.flush();
                
                // 最終進捗通知
                notifyProgress(fileSize, fileSize);
                
                nativeLog("d", "File sent successfully: " + totalBytes + " bytes");
                
                JSObject result = new JSObject();
                result.put("success", true);
                result.put("bytesTransferred", totalBytes);
                result.put("fileName", file.getName());
                call.resolve(result);
                
            } catch (IOException e) {
                nativeLog("e", "File transfer error", e);
                call.reject("File transfer failed: " + e.getMessage());
            } finally {
                closeQuietly(fileInputStream);
                closeQuietly(outputStream);
                closeQuietly(socket);
            }
        }).start();
    }
    
    @PluginMethod
    public void startFileServer(PluginCall call) {
        int port = call.getInt("port", FILE_TRANSFER_PORT);

        // Only listen on the Wi-Fi Direct interface. Binding to all interfaces would let
        // anyone on the same infrastructure Wi-Fi network push files into the app.
        final InetAddress bindAddress = resolveP2pBindAddress();
        if (bindAddress == null) {
            call.reject("Wi-Fi Direct group is not ready");
            return;
        }

        // 🔧 修正: 既に起動中の場合は重複呼び出しを拒否
        if (!isServerStarting.compareAndSet(false, true)) {
            nativeLog("d", "⚠️ Server already starting, rejecting duplicate call");
            JSObject result = new JSObject();
            result.put("success", true);
            result.put("alreadyStarting", true);
            call.resolve(result);
            return;
        }

        // 🔧 修正: synchronized ブロックでスレッドセーフに
        synchronized (serverLock) {
            // 🔧 修正: 既にサーバーが動いている場合は再利用
            if (serverSocket != null && !serverSocket.isClosed() && isServerRunning.get()) {
                nativeLog("d", "♻️ File server already running on port " + port + ", reusing...");
                isServerStarting.set(false);  // 🔧 フラグを下げる
                JSObject result = new JSObject();
                result.put("success", true);
                result.put("port", port);
                result.put("reused", true);
                call.resolve(result);
                return;
            }

            // 既存のサーバーを完全に停止
            stopFileServerInternal();
            
            // ポートが解放されるまで待つ
            try {
                Thread.sleep(500);
            } catch (InterruptedException e) {
                nativeLog("e", "Sleep interrupted", e);
            }

            serverThread = new Thread(() -> {
            try {
                serverSocket = new ServerSocket();
                // SO_REUSEADDR only takes effect when set before bind().
                serverSocket.setReuseAddress(true);
                serverSocket.bind(new InetSocketAddress(bindAddress, port));
                isServerRunning.set(true);
                isServerStarting.set(false);  // 🔧 ServerSocket作成完了、フラグを下げる
                
                nativeLog("d", "📡 File server started on " + bindAddress.getHostAddress() + ":" + port);
                
                JSObject startResult = new JSObject();
                startResult.put("success", true);
                startResult.put("port", port);
                call.resolve(startResult);
                
                // 🔧 修正: 無限ループで複数のファイル転送を受信
                while (isServerRunning.get() && !serverSocket.isClosed()) {
                    Socket client = null;
                    InputStream inputStream = null;
                    
                    try {
                        nativeLog("d", "⏳ Waiting for client connection...");
                        
                        // クライアント接続を待機
                        client = serverSocket.accept();
                        InetAddress clientAddress = client.getInetAddress();
                        nativeLog("d", "✅ Client connected: " + clientAddress);

                        if (!isSameSubnet24(bindAddress, clientAddress)) {
                            nativeLog("w", "Rejected connection from outside the Wi-Fi Direct group: " + clientAddress);
                            continue;
                        }

                        // A stalled peer must not block the receive loop forever.
                        client.setSoTimeout(CLIENT_SOCKET_TIMEOUT_MS);
                        inputStream = client.getInputStream();
                        DataInputStream in = new DataInputStream(new BufferedInputStream(inputStream));
                        
                        // ファイル名を受信（256バイト）。read()は途中までしか読まない場合があるためreadFullyを使う
                        byte[] header = new byte[FILE_NAME_HEADER_BYTES];
                        in.readFully(header);
                        int nameLength = 0;
                        while (nameLength < header.length && header[nameLength] != 0) {
                            nameLength++;
                        }
                        String fileName = new String(header, 0, nameLength, StandardCharsets.UTF_8).trim();
                        
                        if (fileName.isEmpty()) {
                            fileName = "received_file_" + System.currentTimeMillis();
                        }
                        
                        // ファイルサイズを受信（8バイト）
                        long fileSize = in.readLong();
                        if (fileSize < 0 || fileSize > MAX_FILE_SIZE_BYTES) {
                            throw new IOException("Rejected file size: " + fileSize + " bytes (max "
                                + (MAX_FILE_SIZE_BYTES / (1024 * 1024)) + " MB)");
                        }
                        
                        nativeLog("d", "📥 Receiving file: " + fileName + " (" + fileSize + " bytes)");
                        
                        // 本文はメモリ上で受信する（上限付き）。ディスクに一時ファイルを残さない
                        ByteArrayOutputStream received = new ByteArrayOutputStream((int) fileSize);
                        byte[] buffer = new byte[8192];
                        long totalBytes = 0;
                        long lastProgressUpdate = 0;
                        
                        while (totalBytes < fileSize) {
                            int toRead = (int) Math.min(buffer.length, fileSize - totalBytes);
                            int bytesRead = in.read(buffer, 0, toRead);
                            if (bytesRead == -1) {
                                throw new EOFException("Connection closed after " + totalBytes
                                    + " of " + fileSize + " bytes");
                            }
                            received.write(buffer, 0, bytesRead);
                            totalBytes += bytesRead;
                            
                            // 進捗通知（100KBごと）
                            if (totalBytes - lastProgressUpdate > 102400) {
                                notifyProgress(totalBytes, fileSize);
                                lastProgressUpdate = totalBytes;
                            }
                        }
                        
                        // 最終進捗通知
                        notifyProgress(fileSize, fileSize);
                        
                        nativeLog("d", "✅ File received successfully: " + totalBytes + " bytes");
                        
                        String fileContent = new String(received.toByteArray(), StandardCharsets.UTF_8);
                        
                        // 受信完了通知（内容も含める）
                        JSObject completeResult = new JSObject();
                        completeResult.put("success", true);
                        completeResult.put("bytesReceived", totalBytes);
                        completeResult.put("fileName", fileName);
                        completeResult.put("fileContent", fileContent);
                        
                        notifyListeners("fileReceived", completeResult);
                        
                        nativeLog("d", "🔄 Ready to receive next file...");
                        
                    } catch (IOException e) {
                        // ServerSocketが閉じられた場合は正常終了
                        if (serverSocket != null && serverSocket.isClosed()) {
                            nativeLog("d", "Server socket closed, exiting receive loop");
                            break;
                        }
                        
                        nativeLog("e", "File receive error", e);
                        
                        if (isServerRunning.get()) {
                            JSObject errorResult = new JSObject();
                            errorResult.put("error", e.getMessage());
                            notifyListeners("fileReceiveError", errorResult);
                        }
                    } finally {
                        // クライアント接続のみクローズ（ServerSocketは維持）
                        closeQuietly(inputStream);
                        closeQuietly(client);
                    }
                }
                
                nativeLog("d", "📡 File server stopped");
                
            } catch (IOException e) {
                nativeLog("e", "Failed to start file server", e);
                isServerStarting.set(false);  // 🔧 エラー時もフラグを下げる
                
                JSObject errorResult = new JSObject();
                errorResult.put("error", e.getMessage());
                notifyListeners("fileReceiveError", errorResult);
                
                call.reject("Failed to start server: " + e.getMessage());
            } finally {
                isServerRunning.set(false);
                
                // ServerSocketを閉じる
                closeQuietly(serverSocket);
                serverSocket = null;
            }
        });
        
        serverThread.start();
        } // synchronized (serverLock) の終わり
    }
    
    @PluginMethod
    public void stopFileServer(PluginCall call) {
        stopFileServerInternal();
        
        JSObject result = new JSObject();
        result.put("success", true);
        call.resolve(result);
    }
    
    private void stopFileServerInternal() {
        synchronized (serverLock) {
            isServerRunning.set(false);
            isServerStarting.set(false);  // 🔧 起動中フラグもリセット
            
            if (serverSocket != null) {
                try {
                    serverSocket.close();
                } catch (IOException e) {
                    nativeLog("e", "Error closing server socket", e);
                }
                serverSocket = null;
            }
            
            if (serverThread != null && serverThread.isAlive()) {
                serverThread.interrupt();
                serverThread = null;
            }
        }
    }
    
    /**
     * Writes to logcat and forwards the line to JS ("nativeLog" event), so the in-app
     * debug log export also shows what happened on the native side.
     */
    private void nativeLog(String level, String message) {
        nativeLog(level, message, null);
    }

    private void nativeLog(String level, String message, Throwable error) {
        String jsLevel;
        switch (level) {
            case "e":
                Log.e(TAG, message, error);
                jsLevel = "error";
                break;
            case "w":
                Log.w(TAG, message, error);
                jsLevel = "warning";
                break;
            default:
                Log.d(TAG, message, error);
                jsLevel = "debug";
                break;
        }
        JSObject entry = new JSObject();
        entry.put("level", jsLevel);
        entry.put("message", error == null ? message : message + ": " + error);
        notifyListeners("nativeLog", entry);
    }

    /** Logs the current group's band/channel and members, the usual reason a peer cannot be seen. */
    private void logGroupInfo(String reason) {
        if (manager == null || channel == null) {
            return;
        }
        try {
            manager.requestGroupInfo(channel, group -> {
                if (group == null) {
                    nativeLog("d", "Group info (" + reason + "): no group");
                    return;
                }
                StringBuilder clients = new StringBuilder();
                for (WifiP2pDevice client : group.getClientList()) {
                    if (clients.length() > 0) clients.append(", ");
                    clients.append(client.deviceName).append(" [").append(client.deviceAddress).append("]");
                }
                String frequency = Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q
                    ? group.getFrequency() + " MHz"
                    : "unknown (Android < 10)";
                WifiP2pDevice owner = group.getOwner();
                nativeLog("d", "Group info (" + reason + "): isGroupOwner=" + group.isGroupOwner()
                    + ", frequency=" + frequency
                    + ", interface=" + group.getInterface()
                    + ", owner=" + (owner != null ? owner.deviceName + " [" + owner.deviceAddress + "]" : "null")
                    + ", clients=" + group.getClientList().size()
                    + (clients.length() > 0 ? " (" + clients + ")" : ""));
            });
        } catch (SecurityException e) {
            nativeLog("w", "Group info unavailable (permission)", e);
        }
    }

    private void unregisterReceiverQuietly() {
        if (receiver != null) {
            try {
                getContext().unregisterReceiver(receiver);
            } catch (IllegalArgumentException e) {
                // Already unregistered
            }
            receiver = null;
        }
    }

    /** Returns this device's IPv4 address on the Wi-Fi Direct group, or null if no group exists. */
    private InetAddress resolveP2pBindAddress() {
        String ownerAddress = groupOwnerAddress;
        if (isGroupOwner && ownerAddress != null) {
            try {
                return InetAddress.getByName(ownerAddress);
            } catch (UnknownHostException e) {
                nativeLog("w", "Invalid group owner address: " + ownerAddress);
            }
        }
        try {
            for (NetworkInterface networkInterface : Collections.list(NetworkInterface.getNetworkInterfaces())) {
                if (!networkInterface.isUp() || !networkInterface.getName().startsWith("p2p")) {
                    continue;
                }
                for (InetAddress address : Collections.list(networkInterface.getInetAddresses())) {
                    if (address instanceof Inet4Address && !address.isLoopbackAddress()) {
                        return address;
                    }
                }
            }
        } catch (SocketException e) {
            nativeLog("w", "Failed to enumerate network interfaces", e);
        }
        return null;
    }

    /** Wi-Fi Direct groups use a single /24 (192.168.49.0/24 on Android). */
    private static boolean isSameSubnet24(InetAddress local, InetAddress remote) {
        if (!(local instanceof Inet4Address) || !(remote instanceof Inet4Address)) {
            return false;
        }
        byte[] a = local.getAddress();
        byte[] b = remote.getAddress();
        return a[0] == b[0] && a[1] == b[1] && a[2] == b[2];
    }

    private void registerReceiver() {
        unregisterReceiverQuietly();
        receiver = new BroadcastReceiver() {
            @Override
            public void onReceive(Context context, Intent intent) {
                String action = intent.getAction();
                
                if (WifiP2pManager.WIFI_P2P_STATE_CHANGED_ACTION.equals(action)) {
                    handleStateChanged(intent);
                }
                else if (WifiP2pManager.WIFI_P2P_PEERS_CHANGED_ACTION.equals(action)) {
                    handlePeersChanged();
                }
                else if (WifiP2pManager.WIFI_P2P_CONNECTION_CHANGED_ACTION.equals(action)) {
                    handleConnectionChanged(intent);
                }
                else if (WifiP2pManager.WIFI_P2P_THIS_DEVICE_CHANGED_ACTION.equals(action)) {
                    handleThisDeviceChanged(intent);
                }
                else if (WifiP2pManager.WIFI_P2P_DISCOVERY_CHANGED_ACTION.equals(action)) {
                    handleDiscoveryChanged(intent);
                }
            }
        };
        
        getContext().registerReceiver(receiver, intentFilter);
    }
    
    private void handleStateChanged(Intent intent) {
        int state = intent.getIntExtra(WifiP2pManager.EXTRA_WIFI_STATE, -1);
        
        JSObject data = new JSObject();
        data.put("enabled", state == WifiP2pManager.WIFI_P2P_STATE_ENABLED);
        
        notifyListeners("wifiP2pStateChanged", data);
        
        nativeLog("d", "Wi-Fi P2P state: " + 
            (state == WifiP2pManager.WIFI_P2P_STATE_ENABLED ? "enabled" : "disabled"));
    }
    
    private void handlePeersChanged() {
        if (manager == null || channel == null) {
            return;
        }
        
        manager.requestPeers(channel, peerList -> {
            peers.clear();
            peers.addAll(peerList.getDeviceList());
            
            nativeLog("d", "=== Peers Changed Event ===");
            nativeLog("d", "Found " + peers.size() + " peer(s)");
            
            try {
                JSONArray peersArray = new JSONArray();
                
                for (WifiP2pDevice device : peers) {
                    JSONObject peer = new JSONObject();
                    peer.put("deviceName", device.deviceName);
                    peer.put("deviceAddress", device.deviceAddress);
                    peer.put("primaryDeviceType", device.primaryDeviceType);
                    peer.put("secondaryDeviceType", device.secondaryDeviceType);
                    peer.put("status", getDeviceStatus(device.status));
                    
                    nativeLog("d", "  Device: " + device.deviceName);
                    nativeLog("d", "    Address: " + device.deviceAddress);
                    nativeLog("d", "    Status: " + getDeviceStatus(device.status) + " (" + device.status + ")");
                    
                    peersArray.put(peer);
                }
                
                JSObject data = new JSObject();
                data.put("peers", peersArray);
                
                notifyListeners("peersChanged", data);
                nativeLog("d", "=== End Peers Changed Event ===");
                
            } catch (JSONException e) {
                nativeLog("e", "Error creating peers JSON", e);
            }
        });
    }
    
    private void handleConnectionChanged(Intent intent) {
        if (manager == null || channel == null) {
            return;
        }
        
        NetworkInfo networkInfo = intent.getParcelableExtra(WifiP2pManager.EXTRA_NETWORK_INFO);
        
        nativeLog("d", "=== Connection Changed Event ===");
        if (networkInfo != null) {
            nativeLog("d", "NetworkInfo state: " + networkInfo.getState());
            nativeLog("d", "NetworkInfo detailed state: " + networkInfo.getDetailedState());
            nativeLog("d", "NetworkInfo isConnected: " + networkInfo.isConnected());
        }
        
        if (networkInfo != null && networkInfo.getState() == NetworkInfo.State.CONNECTING) {
            // Negotiation in progress: not connected yet, but not a disconnection either.
            nativeLog("d", "Connection in progress, waiting for the group to form");
        } else if (networkInfo != null && networkInfo.isConnected()) {
            nativeLog("d", "Network is connected, requesting connection info...");
            // 接続情報を取得
            manager.requestConnectionInfo(channel, info -> {
                connectionInfo = info;
                isGroupOwner = info.isGroupOwner;
                
                if (info.groupOwnerAddress != null) {
                    groupOwnerAddress = info.groupOwnerAddress.getHostAddress();
                }
                
                nativeLog("d", "✅ Connected successfully!");
                logGroupInfo("connection changed");
                nativeLog("d", "Group Formed: " + info.groupFormed);
                nativeLog("d", "Is Group Owner: " + isGroupOwner);
                nativeLog("d", "Group Owner Address: " + groupOwnerAddress);
                
                JSObject data = new JSObject();
                data.put("groupFormed", info.groupFormed);
                data.put("isGroupOwner", isGroupOwner);
                data.put("groupOwnerAddress", groupOwnerAddress);
                
                notifyListeners("connectionChanged", data);
            });
        } else {
            // 切断された
            nativeLog("d", "❌ Connection lost or not established");
            connectionInfo = null;
            isGroupOwner = false;
            groupOwnerAddress = null;
            
            JSObject data = new JSObject();
            data.put("groupFormed", false);
            data.put("isGroupOwner", false);
            data.put("groupOwnerAddress", null);
            
            notifyListeners("connectionChanged", data);
            
            nativeLog("d", "Disconnected");
        }
        nativeLog("d", "=== End Connection Changed Event ===");
    }
    
    // Android stops peer discovery on its own (about two minutes, or once a group forms);
    // tell JS so it can start it again while the share screen is still open.
    private void handleDiscoveryChanged(Intent intent) {
        int state = intent.getIntExtra(WifiP2pManager.EXTRA_DISCOVERY_STATE, -1);
        boolean discovering = state == WifiP2pManager.WIFI_P2P_DISCOVERY_STARTED;
        nativeLog("d", "Peer discovery " + (discovering ? "started" : "stopped"));

        JSObject data = new JSObject();
        data.put("discovering", discovering);
        notifyListeners("discoveryStateChanged", data);
    }

    private void handleThisDeviceChanged(Intent intent) {
        WifiP2pDevice device = intent.getParcelableExtra(
            WifiP2pManager.EXTRA_WIFI_P2P_DEVICE
        );
        
        if (device != null) {
            nativeLog("d", "This device: " + device.deviceName + " (" + device.deviceAddress + "), status="
                + getDeviceStatus(device.status) + ", Android " + Build.VERSION.RELEASE
                + " (" + Build.MANUFACTURER + " " + Build.MODEL + ")");
        }
    }
    
    private void notifyProgress(long bytesTransferred, long totalBytes) {
        JSObject data = new JSObject();
        data.put("bytesTransferred", bytesTransferred);
        data.put("totalBytes", totalBytes);
        data.put("progress", (double) bytesTransferred / totalBytes);
        
        notifyListeners("transferProgress", data);
    }
    
    private String getErrorMessage(int reason) {
        switch (reason) {
            case WifiP2pManager.ERROR:
                return "Internal error - Wi-Fiと位置情報サービスを確認してください";
            case WifiP2pManager.P2P_UNSUPPORTED:
                return "Wi-Fi Direct is not supported";
            case WifiP2pManager.BUSY:
                return "System is busy - 少し待ってから再試行してください";
            case WifiP2pManager.NO_SERVICE_REQUESTS:
                return "No service requests";
            default:
                return "Unknown error: " + reason;
        }
    }
    
    private String getDeviceStatus(int status) {
        switch (status) {
            case WifiP2pDevice.CONNECTED:
                return "connected";
            case WifiP2pDevice.INVITED:
                return "invited";
            case WifiP2pDevice.FAILED:
                return "failed";
            case WifiP2pDevice.AVAILABLE:
                return "available";
            case WifiP2pDevice.UNAVAILABLE:
                return "unavailable";
            default:
                return "unknown";
        }
    }
    
    private void closeQuietly(Closeable closeable) {
        if (closeable != null) {
            try {
                closeable.close();
            } catch (IOException e) {
                // Ignore
            }
        }
    }
    
    private void closeQuietly(Socket socket) {
        if (socket != null) {
            try {
                socket.close();
            } catch (IOException e) {
                // Ignore
            }
        }
    }
    
    private void closeQuietly(ServerSocket socket) {
        if (socket != null) {
            try {
                socket.close();
            } catch (IOException e) {
                // Ignore
            }
        }
    }
    
    @Override
    protected void handleOnDestroy() {
        // サーバーを停止
        stopFileServerInternal();
        
        // BroadcastReceiverの解除
        unregisterReceiverQuietly();
        
        // Wi-Fi Directの切断
        if (manager != null && channel != null) {
            manager.removeGroup(channel, null);
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
                channel.close();
            }
            channel = null;
        }
        
        super.handleOnDestroy();
    }
}