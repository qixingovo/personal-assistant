import test from 'node:test';
import assert from 'node:assert/strict';
import crypto from 'node:crypto';
import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import { spawn } from 'node:child_process';
import { fileURLToPath } from 'node:url';

const __dirname = path.dirname(fileURLToPath(import.meta.url));
const serverScript = path.join(__dirname, 'server.mjs');

function deriveAuthVerifier(username, password) {
  const cleanUser = username.trim().toLowerCase();
  const salt = Buffer.from(`pa-auth-v1:${cleanUser}`, 'utf8');
  const raw = crypto.pbkdf2Sync(password.trim(), salt, 120_000, 32, 'sha256');
  return raw.toString('base64url').replace(/=+$/, '');
}

async function waitForServer(baseUrl) {
  for (let i = 0; i < 40; i += 1) {
    try {
      const r = await fetch(`${baseUrl}/v1/health`);
      if (r.ok) return;
    } catch {}
    await new Promise((r) => setTimeout(r, 100));
  }
  throw new Error('cloud-backup server failed to start in time');
}

test('cloud-backup workbench supports role, scopePaths, incremental events, steer, and approvals', async () => {
  const tmpDir = fs.mkdtempSync(path.join(os.tmpdir(), 'pa-wb-test-'));
  const port = 33000 + Math.floor(Math.random() * 10000);
  const baseUrl = `http://127.0.0.1:${port}`;
  const proc = spawn(process.execPath, [serverScript], {
    env: {
      ...process.env,
      PA_BACKUP_HOST: '127.0.0.1',
      PA_BACKUP_PORT: String(port),
      PA_BACKUP_DATA_DIR: tmpDir,
    },
    stdio: 'ignore',
  });

  try {
    await waitForServer(baseUrl);
    const username = 'tester_wb';
    const verifier = deriveAuthVerifier(username, 'secret123');
    const regResp = await fetch(`${baseUrl}/v1/auth/register`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ username, authVerifier: verifier, deviceLabel: 'node-test' }),
    });
    assert.equal(regResp.status, 201);
    const regData = await regResp.json();
    const authHeaders = {
      Authorization: `Bearer ${regData.token}`,
      'Content-Type': 'application/json',
    };

    // 1. Create task with role, pipeline & scopePaths
    const createResp = await fetch(`${baseUrl}/v1/workbench/tasks`, {
      method: 'POST',
      headers: authHeaders,
      body: JSON.stringify({
        title: '三阶段任务',
        prompt: '改造模块 A',
        kind: 'coding',
        role: 'explore',
        pipeline: true,
        scopePaths: ['apps/cowork', 'packages/tools'],
      }),
    });
    assert.equal(createResp.status, 200);
    const created = await createResp.json();
    const tid = created.id;
    assert.equal(created.task.role, 'explore');
    assert.equal(created.task.pipeline, true);
    assert.deepEqual(created.task.scopePaths, ['apps/cowork', 'packages/tools']);

    // 2. Claim moves queued -> running
    const claim1 = await (await fetch(`${baseUrl}/v1/workbench/claim`, { method: 'POST', headers: authHeaders, body: '{}' })).json();
    assert.equal(claim1.task.id, tid);
    assert.equal(claim1.task.status, 'running');

    // 3. Worker pushes incremental event + pending approval
    const evResp = await fetch(`${baseUrl}/v1/workbench/tasks/${tid}/events`, {
      method: 'POST',
      headers: authHeaders,
      body: JSON.stringify({ type: 'tool_start', tool: 'read_file', arguments: '{"path":"a.py"}' }),
    });
    assert.equal(evResp.status, 200);

    const aprReqResp = await fetch(`${baseUrl}/v1/workbench/tasks/${tid}/approvals`, {
      method: 'POST',
      headers: authHeaders,
      body: JSON.stringify({ tokenId: 'apr_test_1', tool: 'run_command', argsSummary: '{"command":"curl x"}', reason: '外部网络访问' }),
    });
    assert.equal(aprReqResp.status, 200);

    // 4. Mobile sends steer & approves token
    const steerResp = await fetch(`${baseUrl}/v1/workbench/tasks/${tid}/steer`, {
      method: 'POST',
      headers: authHeaders,
      body: JSON.stringify({ message: '优先补测试', mode: 'interrupt' }),
    });
    assert.equal(steerResp.status, 200);

    const decResp = await fetch(`${baseUrl}/v1/workbench/tasks/${tid}/approvals/apr_test_1`, {
      method: 'POST',
      headers: authHeaders,
      body: JSON.stringify({ decision: 'approve' }),
    });
    assert.equal(decResp.status, 200);
    assert.equal((await decResp.json()).approval.status, 'approved');

    // 5. Next claim delivers active_controls once
    const claim2 = await (await fetch(`${baseUrl}/v1/workbench/claim`, { method: 'POST', headers: authHeaders, body: '{}' })).json();
    assert.equal(claim2.active_controls.length, 1);
    assert.equal(claim2.active_controls[0].steers[0].mode, 'interrupt');
    assert.equal(claim2.active_controls[0].approvals[0].status, 'approved');

    const claim3 = await (await fetch(`${baseUrl}/v1/workbench/claim`, { method: 'POST', headers: authHeaders, body: '{}' })).json();
    assert.equal(claim3.active_controls.length, 0);
  } finally {
    proc.kill();
    fs.rmSync(tmpDir, { recursive: true, force: true });
  }
});
