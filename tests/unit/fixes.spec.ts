import { mount, flushPromises } from '@vue/test-utils';
import { createPinia, setActivePinia } from 'pinia';
import { createI18n } from 'vue-i18n';
import { defineComponent } from 'vue';
import { beforeEach, describe, expect, it, vi } from 'vitest';

type Listener = (data: any) => unknown;

const plugin = vi.hoisted(() => {
  const active = new Map<string, Set<(data: any) => unknown>>();
  return {
    active,
    emit: async (event: string, data: any) => {
      for (const fn of [...(active.get(event) ?? [])]) await fn(data);
    },
    count: () => [...active.values()].reduce((sum, set) => sum + set.size, 0),
    discoverPeers: vi.fn(async () => ({ success: true })),
    sendFile: vi.fn(async () => ({ success: true, bytesTransferred: 1, fileName: 'x.md' })),
  };
});

vi.mock('@capacitor/core', () => ({
  Capacitor: { getPlatform: () => 'android', isNativePlatform: () => false },
  registerPlugin: () => ({}),
}));

vi.mock('@/plugins/wifi-direct', () => {
  const ok = async () => ({ success: true });
  return {
    WifiDirect: {
      ensurePermissions: vi.fn(async () => ({ granted: true, permission: 'nearbyDevices' })),
      initialize: ok,
      createGroup: ok,
      removeGroup: ok,
      discoverPeers: plugin.discoverPeers,
      sendFile: plugin.sendFile,
      stopPeerDiscovery: ok,
      stopFileServer: ok,
      disconnect: ok,
      // Like Capacitor, addListener resolves to a handle asynchronously.
      addListener: (event: string, fn: Listener) => {
        if (!plugin.active.has(event)) plugin.active.set(event, new Set());
        plugin.active.get(event)!.add(fn);
        return Promise.resolve({ remove: async () => { plugin.active.get(event)!.delete(fn); } });
      },
    },
  };
});

vi.mock('@capacitor/filesystem', () => ({
  Directory: { Data: 'DATA', Cache: 'CACHE' },
  Encoding: { UTF8: 'utf8' },
  Filesystem: {
    writeFile: vi.fn(async () => ({ uri: 'file:///cache/x.md' })),
    getUri: vi.fn(async () => ({ uri: 'file:///cache/x.md' })),
    deleteFile: vi.fn(async () => undefined),
    rmdir: vi.fn(async () => undefined),
  },
}));

vi.mock('@ionic/vue', () => {
  const overlay = { create: vi.fn(async () => ({ present: vi.fn() })) };
  return { toastController: overlay, alertController: overlay };
});

import { useWifiDirectShare } from '@/composables/useWifiDirectShare';
import { useDebugLogger } from '@/composables/useDebugLogger';
import { useFileStore } from '@/stores/fileStore';
import { useSettingsStore } from '@/stores/settingsStore';
import { ensureMarkdownExtension, sanitizeFileName } from '@/utils/markdown';

function mountShare() {
  let share!: ReturnType<typeof useWifiDirectShare>;
  const i18n = createI18n({ legacy: false, locale: 'en', missingWarn: false, fallbackWarn: false });
  mount(defineComponent({
    setup() {
      share = useWifiDirectShare();
      return () => null;
    },
  }), { global: { plugins: [i18n] } });
  return share;
}

beforeEach(() => {
  setActivePinia(createPinia());
  localStorage.clear();
  plugin.active.clear();
  plugin.discoverPeers.mockClear();
  plugin.sendFile.mockClear();
  vi.useRealTimers();
});

describe('Wi-Fi Direct sharing', () => {
  it('removes listeners on stop so a second session does not duplicate events', async () => {
    const share = mountShare();
    vi.useFakeTimers();

    const first = share.startSharing('receive');
    await vi.runAllTimersAsync();
    expect(await first).toBe(true);
    const perSession = plugin.count();
    expect(perSession).toBeGreaterThan(0);

    const stop = share.stopSharing();
    await vi.runAllTimersAsync();
    await stop;
    expect(plugin.count()).toBe(0);

    const second = share.startSharing('receive');
    await vi.runAllTimersAsync();
    expect(await second).toBe(true);
    expect(plugin.count()).toBe(perSession);
  });

  it('adds a received file without replacing the file open in the editor', async () => {
    const fileStore = useFileStore();
    const open = fileStore.createFile('Open.md');
    const share = mountShare();
    vi.useFakeTimers();
    const started = share.startSharing('receive');
    await vi.runAllTimersAsync();
    await started;

    await plugin.emit('fileReceived', {
      success: true,
      bytesReceived: 5,
      fileName: 'markdown_1700000000000.md',
      fileContent: '# hi',
    });
    await flushPromises();

    expect(fileStore.currentFile?.id).toBe(open.id);
    expect(fileStore.files).toHaveLength(2);
    const received = fileStore.files.find(f => f.id !== open.id)!;
    expect(received.content).toBe('# hi');
    expect(received.name).toMatch(/\.md$/);
    expect(received.name).not.toContain('markdown_');
  });
});

describe('sending', () => {
  it('sends once per connection and allows sending again after reconnecting', async () => {
    const share = mountShare();
    vi.useFakeTimers();
    const started = share.startSharing('send');
    await vi.runAllTimersAsync();
    await started;
    await plugin.emit('connectionChanged', { groupFormed: true, isGroupOwner: false, groupOwnerAddress: '192.168.49.1' });

    // A tap can arrive as both touchend and click; only one transfer must start.
    await Promise.all([share.sendMarkdown('# hi'), share.sendMarkdown('# hi')]);
    expect(plugin.sendFile).toHaveBeenCalledTimes(1);
    expect(share.hasSent.value).toBe(true);

    await share.sendMarkdown('# hi');
    expect(plugin.sendFile).toHaveBeenCalledTimes(1);

    await plugin.emit('connectionChanged', { groupFormed: false, isGroupOwner: false, groupOwnerAddress: null });
    await plugin.emit('connectionChanged', { groupFormed: true, isGroupOwner: false, groupOwnerAddress: '192.168.49.1' });
    expect(share.hasSent.value).toBe(false);
    await share.sendMarkdown('# hi');
    expect(plugin.sendFile).toHaveBeenCalledTimes(2);
  });

  it('allows retrying after a failed send', async () => {
    const share = mountShare();
    vi.useFakeTimers();
    const started = share.startSharing('send');
    await vi.runAllTimersAsync();
    await started;
    await plugin.emit('connectionChanged', { groupFormed: true, isGroupOwner: false, groupOwnerAddress: '192.168.49.1' });

    plugin.sendFile.mockRejectedValueOnce(new Error('reset'));
    await share.sendMarkdown('# hi');
    expect(share.hasSent.value).toBe(false);
    expect(share.isSending.value).toBe(false);
    await share.sendMarkdown('# hi');
    expect(plugin.sendFile).toHaveBeenCalledTimes(2);
    expect(share.hasSent.value).toBe(true);
  });
});

describe('peer discovery', () => {
  it('keeps the receiver discoverable by running peer discovery as Group Owner', async () => {
    const share = mountShare();
    vi.useFakeTimers();
    const started = share.startSharing('receive');
    await vi.runAllTimersAsync();
    await started;
    expect(plugin.discoverPeers).toHaveBeenCalled();
  });

  it('restarts discovery when Android stops it, until sharing stops', async () => {
    const share = mountShare();
    vi.useFakeTimers();
    const started = share.startSharing('send');
    await vi.runAllTimersAsync();
    await started;
    plugin.discoverPeers.mockClear();

    await plugin.emit('discoveryStateChanged', { discovering: false });
    await vi.advanceTimersByTimeAsync(3000);
    expect(plugin.discoverPeers).toHaveBeenCalledTimes(1);

    // Connected senders do not need discovery any more.
    await plugin.emit('connectionChanged', { groupFormed: true, isGroupOwner: false, groupOwnerAddress: '192.168.49.1' });
    await plugin.emit('discoveryStateChanged', { discovering: false });
    await vi.advanceTimersByTimeAsync(3000);
    expect(plugin.discoverPeers).toHaveBeenCalledTimes(1);

    // A dropped connection resumes the search.
    await plugin.emit('connectionChanged', { groupFormed: false, isGroupOwner: false, groupOwnerAddress: null });
    await vi.advanceTimersByTimeAsync(3000);
    expect(plugin.discoverPeers).toHaveBeenCalledTimes(2);

    await plugin.emit('discoveryStateChanged', { discovering: false });
    const stop = share.stopSharing();
    await vi.runAllTimersAsync();
    await stop;
    expect(plugin.discoverPeers).toHaveBeenCalledTimes(2);
  });

  it('clears the stale peer list and searches again on rescan', async () => {
    const share = mountShare();
    vi.useFakeTimers();
    const started = share.startSharing('send');
    await vi.runAllTimersAsync();
    await started;
    await plugin.emit('peersChanged', { peers: [{ deviceName: 'old', deviceAddress: 'aa', primaryDeviceType: '', status: 'available' }] });
    expect(share.peers.value).toHaveLength(1);
    plugin.discoverPeers.mockClear();

    await share.rescanPeers();
    expect(share.peers.value).toHaveLength(0);
    expect(plugin.discoverPeers).toHaveBeenCalledTimes(1);
  });
});

describe('debug log', () => {
  it('records native log lines, including those sent during initialize', async () => {
    const share = mountShare();
    vi.useFakeTimers();
    const started = share.startSharing('send');
    await vi.runAllTimersAsync();
    await started;
    await plugin.emit('nativeLog', { level: 'warning', message: 'Group info: frequency=5180 MHz' });

    const text = useDebugLogger().getFormattedLogs();
    expect(text).toContain('[WARNING] [Native]');
    expect(text).toContain('frequency=5180 MHz');
  });
});

describe('storage robustness', () => {
  it('keeps a copy of unreadable files data instead of overwriting it', async () => {
    localStorage.setItem('koremd-files', '{not json');
    const fileStore = useFileStore();
    await fileStore.loadFiles();

    expect(fileStore.files).toEqual([]);
    const backupKey = Object.keys(localStorage).find(k => k.startsWith('koremd-files.corrupt-'));
    expect(backupKey).toBeDefined();
    expect(localStorage.getItem(backupKey!)).toBe('{not json');
  });

  it('starts with default settings when stored settings are corrupted', () => {
    localStorage.setItem('koremd-settings', '{broken');
    const settings = useSettingsStore();
    expect(() => settings.loadSettings()).not.toThrow();
    expect(settings.settings.fontSize).toBe(16);
  });
});

describe('file names', () => {
  it('replaces path separators and reserved characters', () => {
    expect(sanitizeFileName('a/b\\c:d?.md')).toBe('a_b_c_d_.md');
    expect(sanitizeFileName('..')).toBe('_');
  });

  it('adds .md only when no text extension is present', () => {
    expect(ensureMarkdownExtension('note')).toBe('note.md');
    expect(ensureMarkdownExtension('note.MD')).toBe('note.MD');
    expect(ensureMarkdownExtension('note.txt')).toBe('note.txt');
  });
});
