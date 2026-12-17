import { marked, type Token } from 'marked';
// Common languages only (~40), instead of bundling all of highlight.js's grammars.
import hljs from 'highlight.js/lib/common';
import DOMPurify from 'dompurify';

// marked v17対応: カスタムレンダラーでシンタックスハイライトを追加
const renderer = new marked.Renderer();

// ✅ marked v17の正しい型定義に対応
renderer.code = function({ text, lang }: { text: string; lang?: string; escaped?: boolean }): string {
  // text を使用（marked v17ではtextプロパティ）
  // lang を使用（marked v17ではlangプロパティ）
  
  if (lang && hljs.getLanguage(lang)) {
    try {
      const highlighted = hljs.highlight(text, { language: lang }).value;
      return `<pre><code class="hljs language-${lang}">${highlighted}</code></pre>`;
    } catch (error) {
      console.error('Highlight error:', error);
    }
  }
  
  try {
    const highlighted = hljs.highlightAuto(text).value;
    return `<pre><code class="hljs">${highlighted}</code></pre>`;
  } catch (error) {
    console.error('Highlight auto error:', error);
    return `<pre><code>${text}</code></pre>`;
  }
};

// marked設定
marked.setOptions({
  renderer: renderer,
  gfm: true,
  breaks: true
});

// ⚠️ セキュリティ: marked() の出力には受信/インポートされたファイルの内容が
// そのまま含まれる可能性があり、生HTML(onerror属性やjavascript:リンク等)が
// 混入し得る。v-html に渡す前に必ず DOMPurify でサニタイズすること。
// (Wi-Fi Direct受信ファイル・ファイルインポートはどちらも中身を検証しないため、
//  ここでの無害化が唯一の防衛線になる)
export function renderMarkdown(content: string): string {
  try {
    const tokens = marked.lexer(content);
    collapseBrTagLineEnds(tokens);
    const rawHtml = marked.parser(tokens);
    // Group lines inside an inert <template> first, then sanitize last so that
    // the HTML handed to v-html is exactly what DOMPurify produced.
    return DOMPurify.sanitize(groupBrLines(rawHtml));
  } catch (error) {
    console.error('Failed to render markdown:', error);
    return '<p>Error rendering markdown</p>';
  }
}

const BR_TAG = /^<br\s*\/?>$/i;

/**
 * 行末に書いた <br> タグの直後の改行を、改行1回として扱う。
 *
 * breaks: true では改行そのものも <br> になるため、"一行目<br>⏎二行目" が
 * <br> 2回（＝空行）になってしまう。VS Code などと同じく、<br> の直後の改行は
 * 無視する。"<br><br>⏎" のように意図して重ねた <br> はそのまま残る。
 */
function collapseBrTagLineEnds(tokens: Token[] | undefined): void {
  if (!Array.isArray(tokens)) return;
  for (let i = 0; i < tokens.length; i++) {
    const token = tokens[i] as any;
    const next = tokens[i + 1] as any;
    if (token.type === 'html' && BR_TAG.test(String(token.raw).trim()) && next?.type === 'br') {
      tokens.splice(i + 1, 1);
    }
    collapseBrTagLineEnds(token.tokens);
    if (Array.isArray(token.items)) token.items.forEach((item: any) => collapseBrTagLineEnds(item.tokens));
    if (Array.isArray(token.header)) token.header.forEach((cell: any) => collapseBrTagLineEnds(cell.tokens));
    if (Array.isArray(token.rows)) {
      token.rows.forEach((row: any[]) => row.forEach((cell: any) => collapseBrTagLineEnds(cell.tokens)));
    }
  }
}

const BLOCK_TAGS = new Set([
  'ADDRESS', 'BLOCKQUOTE', 'DETAILS', 'DIV', 'DL', 'FIGURE', 'H1', 'H2', 'H3', 'H4', 'H5', 'H6',
  'HR', 'OL', 'P', 'PRE', 'TABLE', 'UL',
]);

/**
 * 段落内の <br>（行末スペース2つ・改行・<br>タグ）で区切られた各行を
 * <span class="md-line"> にまとめる。
 *
 * CSS の line-height は「<br>による改行」と「画面幅による折り返し」の両方に効くため、
 * 行を要素として分けることで <br> の行間だけを個別に詰められるようにする。
 * 太字やリンクの途中にある <br> は、Range.extractContents() が
 * 装飾要素を行ごとに複製してくれるので、見た目の装飾は崩れない。
 * <template> の中身は描画もスクリプト実行もされないため、サニタイズ前に処理し、
 * 結果は必ず DOMPurify に通す（renderMarkdown を参照）。
 */
export function groupBrLines(html: string): string {
  if (typeof document === 'undefined' || !html.includes('<br')) return html;

  const template = document.createElement('template');
  template.innerHTML = html;

  template.content.querySelectorAll('p, li').forEach((block) => {
    // A list item that holds a nested list or paragraph is left as is.
    if (Array.from(block.children).some(child => BLOCK_TAGS.has(child.tagName))) return;

    const brs = Array.from(block.querySelectorAll('br'));
    if (brs.length === 0) return;

    const lines: DocumentFragment[] = [];
    for (const br of brs) {
      const range = document.createRange();
      range.setStart(block, 0);
      range.setEndBefore(br);
      lines.push(range.extractContents());
      br.remove();
    }
    const rest = document.createRange();
    rest.selectNodeContents(block);
    const lastLine = rest.extractContents();
    // A trailing <br> does not start a visible line in normal HTML either.
    if (lastLine.textContent?.trim() || lastLine.querySelector?.('img, input')) {
      lines.push(lastLine);
    }

    for (const line of lines) {
      const span = document.createElement('span');
      span.className = 'md-line';
      span.append(line);
      // Consecutive <br> tags produce an empty line; keep its height visible.
      if (!span.textContent?.trim() && !span.querySelector('img, input')) {
        span.classList.add('md-line-empty');
      }
      block.append(span);
    }
  });

  return template.innerHTML;
}

export function getWordCount(text: string): number {
  return text.length;
}

export function sanitizeFileName(name: string): string {
  const cleaned = name.replace(/[<>:"/\\|?*\u0000-\u001f]/g, '_').trim();
  // Names such as "." or ".." would resolve to a directory, not a file.
  return /^\.+$/.test(cleaned) ? '_' : cleaned;
}

export function ensureMarkdownExtension(name: string): string {
  return /\.(md|markdown|txt)$/i.test(name) ? name : `${name}.md`;
}