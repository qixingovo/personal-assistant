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

    // 6. Heartbeat with connectors summary & 5G connector RPC invoke -> claim -> approval -> complete
    const hbResp = await fetch(`${baseUrl}/v1/workbench/heartbeat`, {
      method: 'POST',
      headers: authHeaders,
      body: JSON.stringify({
        host: 'TEST-PC',
        coding_runner: 'claude',
        connectors: {
          policies: { files: 'allow', screen: 'approve' },
          allowed_root_names: ['Desktop'],
          rag: { doc_count: 12, chunk_count: 48, embed_mode: 'local-hybrid' },
        },
        ongoing_tasks: [{ id: 't_local_1', title: '本地任务', status: 'running', role: 'implement' }],
        recent_traces: [{ id: 'ev_1', category: 'rag', tool: 'rag.search', status: 'completed', summary: '命中 3 条', at: '2026-11-27T12:00:00Z' }],
      }),
    });
    assert.equal(hbResp.status, 200);
    const stResp = await (await fetch(`${baseUrl}/v1/workbench/status`, { headers: authHeaders })).json();
    assert.equal(stResp.online, true);
    assert.deepEqual(stResp.connectors.allowed_root_names, ['Desktop']);
    assert.equal(stResp.rag.doc_count, 12);

    const ongoingResp = await (await fetch(`${baseUrl}/v1/workbench/ongoing`, { headers: authHeaders })).json();
    assert.equal(ongoingResp.ok, true);
    assert.equal(ongoingResp.rag.chunk_count, 48);
    assert.equal(ongoingResp.desktop_ongoing.length, 1);
    assert.equal(ongoingResp.desktop_traces[0].category, 'rag');
    assert.equal(ongoingResp.cloud_tasks.length, 1);

    // Invoke connector concurrently while simulating PC claim + complete
    const invokePromise = fetch(`${baseUrl}/v1/workbench/connectors/invoke`, {
      method: 'POST',
      headers: authHeaders,
      body: JSON.stringify({ action: 'system.info', args: {}, waitMs: 5000 }),
    }).then((r) => r.json());

    let claimedCall = null;
    for (let i = 0; i < 20; i += 1) {
      const c = await (await fetch(`${baseUrl}/v1/workbench/claim`, { method: 'POST', headers: authHeaders, body: '{}' })).json();
      if (c.connector_calls && c.connector_calls.length > 0) {
        claimedCall = c.connector_calls[0];
        break;
      }
      await new Promise((r) => setTimeout(r, 30));
    }
    assert.ok(claimedCall, 'expected queued connector call to be claimed');
    assert.equal(claimedCall.action, 'system.info');

    const compResp = await fetch(`${baseUrl}/v1/workbench/connectors/calls/${claimedCall.id}/complete`, {
      method: 'POST',
      headers: authHeaders,
      body: JSON.stringify({ status: 'completed', ok: true, summary: '主机 TEST-PC', data: { host: 'TEST-PC' } }),
    });
    assert.equal(compResp.status, 200);

    const invokeRes = await invokePromise;
    assert.equal(invokeRes.ok, true);
    assert.equal(invokeRes.call.status, 'completed');
    assert.equal(invokeRes.call.data.host, 'TEST-PC');

    // 7. Cross-device Interactive Card sync -> event -> list -> delete
    const cardUpResp = await (await fetch(`${baseUrl}/v1/workbench/cards`, {
      method: 'POST',
      headers: authHeaders,
      body: JSON.stringify({
        id: 'card_sync_1',
        title: '每周习惯打卡',
        kind: 'a2ui',
        spec: { type: 'checklist', title: '每周习惯打卡', items: [{ id: 'w', label: '喝水' }] },
        state: { checked: { w: false } },
      }),
    })).json();
    assert.equal(cardUpResp.ok, true);
    assert.equal(cardUpResp.card.id, 'card_sync_1');

    const cardEvResp = await (await fetch(`${baseUrl}/v1/workbench/cards/card_sync_1/event`, {
      method: 'POST',
      headers: authHeaders,
      body: JSON.stringify({ eventName: 'save_state', state: { checked: { w: true } }, source: 'android' }),
    })).json();
    assert.equal(cardEvResp.ok, true);
    assert.equal(cardEvResp.card.state.checked.w, true);

    const cardListResp = await (await fetch(`${baseUrl}/v1/workbench/cards`, { headers: authHeaders })).json();
    assert.equal(cardListResp.cards.length, 1);
    assert.equal(cardListResp.cards[0].events.length, 1);

    const cardDelResp = await (await fetch(`${baseUrl}/v1/workbench/cards/card_sync_1/delete`, {
      method: 'POST',
      headers: authHeaders,
      body: '{}',
    })).json();
    assert.equal(cardDelResp.ok, true);
  } finally {
    proc.kill();
    fs.rmSync(tmpDir, { recursive: true, force: true });
  }
});
