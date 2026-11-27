import { spawnSync } from 'node:child_process'
import fs from 'node:fs'
import os from 'node:os'
import path from 'node:path'
import { fileURLToPath } from 'node:url'

const __dirname = path.dirname(fileURLToPath(import.meta.url))
const desktopDir = path.resolve(__dirname, '..')
const args = process.argv.slice(2)

const targetDir =
  process.env.CARGO_TARGET_DIR ||
  path.join(process.env.LOCALAPPDATA || os.tmpdir(), 'pa-desktop-target')

const env = {
  ...process.env,
  CARGO_TARGET_DIR: targetDir,
}

const tauriBin = path.join(
  desktopDir,
  'node_modules',
  '.bin',
  process.platform === 'win32' ? 'tauri.cmd' : 'tauri',
)

const result = spawnSync(`"${tauriBin}"`, args, {
  cwd: desktopDir,
  env,
  stdio: 'inherit',
  shell: true,
})

if (result.error) {
  console.error(result.error)
  process.exit(1)
}
if ((result.status ?? 1) !== 0) {
  process.exit(result.status ?? 1)
}

if (args.includes('build')) {
  const distDir = path.join(desktopDir, 'dist')
  fs.mkdirSync(distDir, { recursive: true })

  const exeSrc = path.join(targetDir, 'release', 'personal-assistant-desktop.exe')
  if (fs.existsSync(exeSrc)) {
    const exeDst = path.join(distDir, 'personal-assistant-desktop.exe')
    fs.copyFileSync(exeSrc, exeDst)
    console.log(`[dist] ${exeDst} (${fs.statSync(exeDst).size} bytes)`)
  }

  const nsisDir = path.join(targetDir, 'release', 'bundle', 'nsis')
  if (fs.existsSync(nsisDir)) {
    for (const name of fs.readdirSync(nsisDir)) {
      if (name.toLowerCase().endsWith('.exe')) {
        const src = path.join(nsisDir, name)
        const dst = path.join(distDir, name)
        fs.copyFileSync(src, dst)
        console.log(`[dist] ${dst} (${fs.statSync(dst).size} bytes)`)
      }
    }
  }
}
