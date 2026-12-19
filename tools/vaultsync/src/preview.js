import { createHash } from 'node:crypto';
import { lstat } from 'node:fs/promises';
import path from 'node:path';
import qr from 'qrcode-generator';
import { comparableRepository, repositoryUrl } from './onboarding.js';
import { makeRunner, trackingTarget } from './git.js';

export async function destination(cwd) {
  const run = makeRunner(cwd);
  const read = async (...args) => (await run(args)).stdout.trim();
  const branch = await read('symbolic-ref', '--short', 'HEAD');
  const { remote, remoteRef, upstream } = await trackingTarget(run, branch);
  const remoteBranch = remoteRef ? remoteRef.slice('refs/heads/'.length) : branch;
  const urls = (await read('remote', 'get-url', '--push', '--all', remote)).split(/\r?\n/);
  if (urls.length !== 1) throw new Error('配置了多个推送地址，请先核对远端。');
  const repository = comparableRepository(urls[0]).replace(/(\w+:\/\/)[^/@\s]+@/g, '$1***@');
  return { branch, remote, remoteBranch, repository, upstream };
}

export function phoneConfig({ repository, remoteBranch }) {
  const url = repositoryUrl(repository);
  const code = 'vaultsync:v1:' + url.slice('https://github.com/'.length) + ':' + encodeURIComponent(remoteBranch);
  const image = qr(0, 'M');
  image.addData(code);
  image.make();
  return { url, remoteBranch, code, gif: image.createDataURL(5).split(',')[1] };
}

export async function preview(cwd) {
  const run = makeRunner(cwd);
  const target = await destination(cwd);
  const head = (await run(['for-each-ref', '--format=%(objectname)', 'refs/heads/' + target.branch])).stdout.trim();
  let ahead = head ? null : 0;
  if (target.upstream) {
    try { ahead = Number((await run(['rev-list', '--count', target.upstream + '..HEAD'])).stdout); }
    catch { /* 远端跟踪引用尚不可用 */ }
  }
  // NUL 分隔避免中文路径被转义。禁用重命名检测，逐项展示旧路径删除与新路径新增。
  const raw = (await run(['--no-optional-locks', 'status', '--porcelain=v1', '-z', '-uall', '--no-renames'])).stdout;
  const changes = new Map();
  for (const row of raw.split('\0')) {
    if (!row) continue;
    const xy = row.slice(0, 2);
    const file = row.slice(3);
    if (xy.includes('U') || xy === 'AA' || xy === 'DD') throw new Error('存在未解决的 Git 冲突，请先处理。');
    if (xy === 'AD') continue;
    const added = xy === '??' || xy.startsWith('A');
    const kind = changes.has(file) ? '修改' : xy.includes('D') ? '删除' : added ? '新增' : '修改';
    changes.set(file, kind);
  }
  const files = [];
  const counts = { notes: 0, images: 0, other: 0 };
  let bytes = 0;
  for (const [file, kind] of changes) {
    const info = kind === '删除' ? null : await lstat(path.join(cwd, file));
    const size = info?.isFile() ? info.size : 0;
    bytes += size;
    counts[/\.md$/i.test(file) ? 'notes' : /\.(png|jpe?g|gif|svg|webp|bmp|avif)$/i.test(file) ? 'images' : 'other']++;
    const flags = [];
    if (/(^|\/)\./.test(file)) flags.push('隐藏路径');
    if (size >= 10 * 1024 * 1024) flags.push('大文件');
    if (info?.isDirectory()) flags.push('嵌套仓库或子模块');
    files.push({ file, kind, size, warning: flags.join('、') });
  }
  const summary = { vaultPath: cwd, ...target, head, ahead, counts, bytes, files };
  return { ...summary, key: createHash('sha256').update(JSON.stringify(summary)).digest('hex') };
}

export async function verifyPreview(cwd, key) {
  if (!key || (await preview(cwd)).key !== key) throw new Error('同步范围已变化，请重新预览并确认。');
}
