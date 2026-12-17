import { defineStore } from 'pinia';
import { ref, computed } from 'vue';
import type { MarkdownFile, ViewMode } from '@/types';
import { Filesystem, Directory, Encoding } from '@capacitor/filesystem';
import { Capacitor } from '@capacitor/core';
import { ensureMarkdownExtension, sanitizeFileName } from '@/utils/markdown';

export const useFileStore = defineStore('files', () => {
  const files = ref<MarkdownFile[]>([]);
  const currentFile = ref<MarkdownFile | null>(null);
  const viewMode = ref<ViewMode>('list');
  const searchQuery = ref('');

  const filteredFiles = computed(() => {
    if (!searchQuery.value) return files.value;
    const query = searchQuery.value.toLowerCase();
    return files.value.filter(file =>
      file.name.toLowerCase().includes(query) ||
      file.content.toLowerCase().includes(query)
    );
  });

  const STORAGE_KEY = 'koremd-files';
  // ✅ アトミック書き込み用: 本体ファイルと一時ファイルのパスを分離
  const FILES_PATH = 'files.json';
  const FILES_TMP_PATH = 'files.json.tmp';
  const isNativePlatform = Capacitor.isNativePlatform();

  function parseFiles(raw: string): MarkdownFile[] {
    const parsed = JSON.parse(raw);
    if (!Array.isArray(parsed)) {
      throw new Error('Stored files data is not an array');
    }
    return parsed;
  }

  // ✅ 壊れたデータは上書きされる前に別名で退避する。
  // (退避しないと、空の一覧で起動した直後の保存で元データが完全に失われる)
  async function backupCorruptData(raw: string) {
    const suffix = `corrupt-${Date.now()}`;
    try {
      if (isNativePlatform) {
        await Filesystem.writeFile({
          path: `files.${suffix}.json`,
          data: raw,
          directory: Directory.Data,
          encoding: Encoding.UTF8,
        });
      } else {
        localStorage.setItem(`${STORAGE_KEY}.${suffix}`, raw);
      }
      console.warn(`Stored files data was unreadable; a copy was kept as ${suffix}`);
    } catch (error) {
      console.error('Failed to back up unreadable files data:', error);
    }
  }

  async function readNativeFile(path: string): Promise<string | null> {
    try {
      const result = await Filesystem.readFile({
        path,
        directory: Directory.Data,
        encoding: Encoding.UTF8,
      });
      return result.data as string;
    } catch {
      return null; // 存在しない
    }
  }

  // ファイル一覧の読み込み
  async function loadFiles() {
    if (!isNativePlatform) {
      const data = localStorage.getItem(STORAGE_KEY);
      if (data === null) {
        files.value = [];
        return;
      }
      try {
        files.value = parseFiles(data);
      } catch (error) {
        await backupCorruptData(data);
        files.value = [];
      }
      return;
    }

    // ネイティブ環境: まずは正規のファイルを読み込む
    const mainData = await readNativeFile(FILES_PATH);
    if (mainData !== null) {
      try {
        files.value = parseFiles(mainData);
        return;
      } catch (error) {
        await backupCorruptData(mainData);
      }
    }

    // ✅ クラッシュ復旧: 「一時ファイルへの書き込みは成功したが rename する前に
    // アプリが強制終了した」場合に備え、一時ファイルからの復元を試みる。
    // (通常のrename成功時は一時ファイルは消費されて存在しないため、
    //  ここに到達するのは異常終了があった場合のみ)
    const tmpData = await readNativeFile(FILES_TMP_PATH);
    if (tmpData !== null) {
      try {
        files.value = parseFiles(tmpData);
        console.warn('Recovered files from files.json.tmp (previous save may have been interrupted)');
        // 復旧できたデータを正規のファイルとして保存し直しておく
        await saveFiles();
        return;
      } catch (error) {
        await backupCorruptData(tmpData);
      }
    }

    console.log('No existing files found, starting fresh');
    files.value = [];
  }

  // ✅ 保存処理を直列化するためのキュー。
  // createFile/updateFile/deleteFile等から立て続けにsaveFiles()が呼ばれても、
  // 書き込みが同時並行で走って一時ファイルを壊すことがないようにする。
  let saveQueue: Promise<void> = Promise.resolve();

  // ファイル一覧の保存（呼び出し側は await してもしなくても良い）
  function saveFiles(): Promise<void> {
    saveQueue = saveQueue
      .catch(() => {
        // 直前の保存が失敗していてもキューは止めない
      })
      .then(() => performSave());
    return saveQueue;
  }

  async function performSave() {
    const data = JSON.stringify(files.value);

    if (!isNativePlatform) {
      try {
        localStorage.setItem(STORAGE_KEY, data);
      } catch (error) {
        console.error('Failed to save files:', error);
      }
      return;
    }

    // ✅ アトミック書き込み: 一時ファイルに書き込んでから rename で本体に反映する。
    // rename は同一ファイルシステム上ではOSレベルでアトミックに実行されるため、
    // 途中でアプリが強制終了しても files.json 本体は「直前の正常な状態」のまま
    // 残り、全ファイル消失には繋がらない。
    try {
      await Filesystem.writeFile({
        path: FILES_TMP_PATH,
        data,
        directory: Directory.Data,
        encoding: Encoding.UTF8,
      });

      await Filesystem.rename({
        from: FILES_TMP_PATH,
        to: FILES_PATH,
        directory: Directory.Data,
      });
    } catch (error) {
      console.error('Failed to save files:', error);
    }
  }

  // 新規ファイル作成
  function createFile(name: string = 'Untitled.md') {
    const newFile: MarkdownFile = {
      id: crypto.randomUUID(),
      name,
      content: '',
      createdAt: Date.now(),
      updatedAt: Date.now(),
    };
    files.value.unshift(newFile);
    currentFile.value = { ...newFile }; // ✅ 深いコピーを作成
    saveFiles();
    return newFile;
  }

  // ファイル更新
  function updateFile(id: string, content: string, name?: string) {
    const file = files.value.find(f => f.id === id);
    if (file) {
      file.content = content;
      if (name) file.name = name;
      file.updatedAt = Date.now();
      saveFiles();
    }
  }

  // ファイル削除
  function deleteFile(id: string) {
    const index = files.value.findIndex(f => f.id === id);
    if (index !== -1) {
      files.value.splice(index, 1);
      if (currentFile.value?.id === id) {
        currentFile.value = null;
      }
      saveFiles();
    }
  }

  // ファイル選択
  function selectFile(id: string) {
    const file = files.value.find(f => f.id === id);
    if (file) {
      // ✅ 深いコピーを作成して参照の問題を回避
      currentFile.value = { ...file };
      console.log('Selected file:', currentFile.value.id);
    } else {
      currentFile.value = null;
      console.warn('File not found:', id);
    }
  }

  // ✅ 追加: currentFileをクリアする関数
  function clearCurrentFile() {
    console.log('Clearing current file');
    currentFile.value = null;
  }

  // ファイルのエクスポート
  async function exportFile(file: MarkdownFile) {
    try {
      // Names containing "/" or other reserved characters would fail to write.
      const exportName = ensureMarkdownExtension(sanitizeFileName(file.name) || 'Untitled');
      if (isNativePlatform) {
        const { Share } = await import('@capacitor/share');
        await Filesystem.writeFile({
          path: exportName,
          data: file.content,
          directory: Directory.Cache,
          encoding: Encoding.UTF8,
        });
        
        const fileUri = await Filesystem.getUri({
          path: exportName,
          directory: Directory.Cache,
        });

        await Share.share({
          title: file.name,
          url: fileUri.uri,
          dialogTitle: 'Export Markdown File',
        });
      } else {
        // Web: ダウンロード
        const blob = new Blob([file.content], { type: 'text/markdown' });
        const url = URL.createObjectURL(blob);
        const a = document.createElement('a');
        a.href = url;
        a.download = exportName;
        a.click();
        URL.revokeObjectURL(url);
      }
    } catch (error) {
      console.error('Failed to export file:', error);
    }
  }

  // ファイルのインポート
  function importFile(name: string, content: string) {
    const newFile: MarkdownFile = {
      id: crypto.randomUUID(),
      name,
      content,
      createdAt: Date.now(),
      updatedAt: Date.now(),
    };
    files.value.unshift(newFile);
    saveFiles();
    return newFile;
  }

  return {
    files,
    currentFile,
    viewMode,
    searchQuery,
    filteredFiles,
    loadFiles,
    createFile,
    updateFile,
    deleteFile,
    selectFile,
    exportFile,
    importFile,
    clearCurrentFile, // ✅ 追加
  };
});