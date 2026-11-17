'use strict';
let connection;
fetch('/api/connection', { cache: 'no-store' }).then(async r => { if (!r.ok) throw new Error('连接信息读取失败'); return r.json(); }).then(data => {
  connection = data;
  document.getElementById('addresses').textContent = data.addresses.join('\n') || '请在 Windows 网络设置中查看 Wi-Fi IPv4 地址，再加 :9901。';
}).catch(e => { document.getElementById('connect-error').textContent = e.message; });
document.getElementById('show-token').addEventListener('click', () => {
  if (!connection) return;
  const el = document.getElementById('token');
  el.hidden = !el.hidden; el.textContent = el.hidden ? '' : connection.token;
  document.getElementById('show-token').textContent = el.hidden ? '显示连接令牌' : '隐藏连接令牌';
});
