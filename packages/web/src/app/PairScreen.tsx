import { useCallback, useState } from 'react'
import { isValidPairCode, normalizePairCode, saveToken } from '../lib/auth.js'
import { PairError, verifyPairCode } from '../lib/pair-api.js'

/**
 * 配对屏：手机/新设备第一次打开时输入电脑上 `pa serve` 打印的 6 位码。
 * 视觉沿用 Today 观感（暖白底、白卡、近黑主按钮）。
 */
export function PairScreen({ onPaired }: { onPaired: () => void }) {
  const [code, setCode] = useState('')
  const [busy, setBusy] = useState(false)
  const [error, setError] = useState<string | null>(null)

  const submit = useCallback(async () => {
    if (busy) return
    if (!isValidPairCode(code)) {
      setError('请输入 6 位配对码')
      return
    }
    setBusy(true)
    setError(null)
    try {
      const result = await verifyPairCode(code)
      saveToken({ token: result.token, expiresAt: result.expiresAt })
      onPaired()
    } catch (err) {
      if (err instanceof PairError) setError(err.message)
      else setError('配对失败，请重试')
      setBusy(false)
    }
  }, [busy, code, onPaired])

  return (
    <div className="flex min-h-dvh items-center justify-center bg-canvas px-5 text-ink">
      <div className="w-full max-w-[400px]">
        <p className="text-[13px] text-muted">连接你的电脑</p>
        <h1 className="mt-1 text-[26px] font-semibold leading-tight tracking-tight">
          输入配对码
        </h1>
        <p className="mt-2 text-[14px] leading-relaxed text-muted">
          在电脑上运行 pa serve，把显示的 6 位数字填在这里。
        </p>

        <form
          className="mt-6"
          onSubmit={(e) => {
            e.preventDefault()
            void submit()
          }}
        >
          <input
            inputMode="numeric"
            autoComplete="one-time-code"
            autoFocus
            value={code}
            onChange={(e) => {
              setCode(normalizePairCode(e.target.value))
              setError(null)
            }}
            placeholder="000000"
            aria-label="配对码"
            className="w-full rounded-2xl bg-surface px-4 py-4 text-center text-[28px] font-semibold tracking-[0.3em] text-ink shadow-card outline-none placeholder:text-stone-300 focus:ring-2 focus:ring-ink/10"
          />

          {error !== null && (
            <p role="alert" className="mt-3 rounded-2xl bg-danger-soft px-4 py-3 text-[13px] text-danger">
              {error}
            </p>
          )}

          <button
            type="submit"
            disabled={busy || code.length !== 6}
            className="mt-4 w-full rounded-2xl bg-ink py-3.5 text-[15px] font-semibold text-white transition-opacity disabled:opacity-40"
          >
            {busy ? '连接中…' : '连接'}
          </button>
        </form>

        <p className="mt-6 text-[12px] leading-relaxed text-faint">
          配对码 5 分钟内有效。连接后这台设备会记住授权，下次打开不用重新输入。
        </p>
      </div>
    </div>
  )
}
