#!/usr/bin/env node
/**
 * GitHub Actions executor for Trine.
 *
 * Polls the control plane as a real device (signed requests), runs one queued turn,
 * reports back, then exits. Meant to be a *second* executor so the queue is not stuck
 * when the Mac is asleep or dead.
 *
 * Env: TRINE_BASE, TRINE_DEVICE_ID, TRINE_DEVICE_SECRET, TRINE_WORK_DIR (optional),
 *      TRINE_MAX_SECONDS (default 300), TRINE_ALLOW_SHELL (default 1).
 */
import { createHash, createHmac, randomUUID } from 'node:crypto';
import { spawn } from 'node:child_process';
import { mkdirSync } from 'node:fs';

const base = (process.env.TRINE_BASE || '').replace(/\/+$/, '');
const deviceId = process.env.TRINE_DEVICE_ID || '';
const secret = process.env.TRINE_DEVICE_SECRET || '';
const workDir = process.env.TRINE_WORK_DIR || process.env.GITHUB_WORKSPACE || process.cwd();
const maxSeconds = Number(process.env.TRINE_MAX_SECONDS || 300);
const allowShell = (process.env.TRINE_ALLOW_SHELL || '1') !== '0';

if (!base || !deviceId || !secret) {
  console.error('missing TRINE_BASE / TRINE_DEVICE_ID / TRINE_DEVICE_SECRET');
  process.exit(2);
}

const sha256 = (text) => createHash('sha256').update(text).digest('hex');

async function call(method, path, body) {
  const bodyText = body ? JSON.stringify(body) : '';
  const timestamp = String(Date.now());
  const nonce = randomUUID().replace(/-/g, '');
  const canonical = [method, path, timestamp, nonce, sha256(bodyText)].join('\n');
  const signature = createHmac('sha256', secret).update(canonical).digest('hex');
  const response = await fetch(base + path, {
    method,
    headers: {
      accept: 'application/json',
      'x-device-secret': secret,
      'x-trine-timestamp': timestamp,
      'x-trine-nonce': nonce,
      'x-trine-signature': signature,
      ...(body ? { 'content-type': 'application/json' } : {}),
    },
    body: body ? bodyText : undefined,
  });
  if (response.status === 204) return null;
  const text = await response.text();
  let data = {};
  try { data = text ? JSON.parse(text) : {}; } catch { data = {}; }
  if (!response.ok) throw Object.assign(new Error(data.error || `HTTP ${response.status}`), { status: response.status, data });
  return data;
}

function runShell(command, timeoutMs) {
  return new Promise((resolve) => {
    const child = spawn('/bin/bash', ['-lc', command], { cwd: workDir, stdio: ['ignore', 'pipe', 'pipe'] });
    let out = '';
    let err = '';
    const clip = (s) => (s.length > 12000 ? `${s.slice(0, 8000)}\n…(${s.length - 12000} chars)…\n${s.slice(-4000)}` : s);
    child.stdout.on('data', (d) => { out += d.toString(); });
    child.stderr.on('data', (d) => { err += d.toString(); });
    const timer = setTimeout(() => { try { child.kill('SIGKILL'); } catch {} }, timeoutMs);
    child.on('close', (code) => {
      clearTimeout(timer);
      resolve({ code: code ?? -1, out: clip(out), err: clip(err) });
    });
  });
}

async function main() {
  mkdirSync(workDir, { recursive: true });
  const deadline = Date.now() + maxSeconds * 1000;
  let task = null;
  while (Date.now() < deadline && !task) {
    try {
      const next = await call('GET', `/api/device/${encodeURIComponent(deviceId)}/next?wait=20`);
      if (next?.task) task = next.task;
    } catch (error) {
      console.error('poll: ' + error.message);
      if ([401, 403, 404].includes(error.status)) process.exit(3);
      await new Promise((r) => setTimeout(r, 5000));
    }
  }
  if (!task) {
    console.log('no task within ' + maxSeconds + 's');
    return;
  }
  console.log(`task ${task.id}: ${String(task.body || '').slice(0, 120)}`);

  const report = async (status, fields) => {
    try {
      await call('POST', `/api/device/${encodeURIComponent(deviceId)}/messages/${encodeURIComponent(task.id)}`, {
        status, leaseToken: task.leaseToken, ...fields,
      });
    } catch (error) {
      console.error('report: ' + error.message);
    }
  };

  await report('running', { result: '已领取，开始执行', detail: { task: task.id, phase: '执行中 · 已 0 秒' } });
  // 只有显式 cmd: 前缀才当命令执行。自然语言任务必须交给真机执行器——
  // 否则用户看到的是 "bash: <任务正文>: command not found"(实测 exit 127),
  // 那既不是"执行失败",也不是"没有执行器",而是把任务当成了 shell。
  const body = String(task.body || '').trim();
  if (!body.startsWith('cmd:')) {
    await report('failed', {
      error: 'GitHub Actions 执行器只接受 cmd: 开头的命令任务;这条请派给手机或电脑',
      errorCode: 'unsupported_by_gha',
    });
    return;
  }
  if (!allowShell) {
    await report('failed', { error: 'this executor runs shell tasks only', errorCode: 'tool_denied' });
    return;
  }
  const result = await runShell(body.slice(4).trim() || 'true', Math.max(30000, maxSeconds * 1000));
  const ok = result.code === 0;
  await report(ok ? 'done' : 'failed', {
    result: ok ? result.out : '',
    error: ok ? '' : `exit ${result.code}\n${result.err || result.out}`.slice(0, 4000),
    errorCode: ok ? '' : 'command_failed',
  });
  console.log('finished: exit=' + result.code);
}

main().catch((error) => { console.error(error.stack || error.message); process.exit(1); });
