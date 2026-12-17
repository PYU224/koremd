import { Capacitor } from '@capacitor/core';
import { WifiDirect } from '@/plugins/wifi-direct';
import type { WifiDirectPermissionAlias } from '@/plugins/wifi-direct/definitions';

export interface WifiDirectPermissionResult {
  granted: boolean;
  permission: WifiDirectPermissionAlias;
}

/**
 * Wi-Fi Direct に必要な実行時権限をリクエストする。
 *
 * Android 13以上は「付近のデバイス」(NEARBY_WIFI_DEVICES)、
 * Android 12以下は位置情報 (ACCESS_FINE_LOCATION) が必要。
 * どちらを要求するかはネイティブ側が OS のバージョンから判断する。
 * (@capacitor/geolocation は GMS を引き込むため使わない)
 */
export async function requestWifiDirectPermissions(): Promise<WifiDirectPermissionResult> {
  if (Capacitor.getPlatform() !== 'android') {
    return { granted: true, permission: 'nearbyDevices' };
  }
  return WifiDirect.ensurePermissions();
}

/**
 * 権限が拒否された場合に表示する、設定画面への誘導メッセージの翻訳キー
 */
export function getPermissionDeniedMessageKey(permission: WifiDirectPermissionAlias): string {
  return permission === 'location'
    ? 'nearbyShare.systemMessages.permissionMessageLocation'
    : 'nearbyShare.systemMessages.permissionMessageNearby';
}
