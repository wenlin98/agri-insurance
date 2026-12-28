// Test-only convenience links. Never pass the order ID into the SDK.
;(() => {
  if (location.origin !== 'http://127.0.0.1:4182') return
  const id = new URL(location.href).searchParams.get('orderId')
  if (!id || !['/m/order/payment-success', '/m/policy/detail'].includes(location.pathname)) return
  const wait = (ms) => new Promise((done) => setTimeout(done, ms))
  const observer = new MutationObserver(show)
  observer.observe(document.getElementById('app'), { childList: true, subtree: true })
  show()
  async function show() {
    const target = document.querySelector('.result-actions a, .policy-banner')
    if (!target) return
    observer.disconnect()
    const card = document.createElement('section')
    card.className = 'result-card replay-tools rr-block'
    card.innerHTML =
      '<div style="font-size:14px;font-weight:600">内测回溯 · 订单号</div><code style="display:block;overflow-wrap:anywhere;user-select:all;margin:8px 0"></code><div style="display:flex;align-items:center;gap:16px;font-size:14px"><button type="button" style="background:none;color:#1768bd">复制订单号</button><a style="color:#1768bd" target="_blank" rel="noopener noreferrer">查看回溯</a><span role="status" style="font-size:12px;color:#58667a">等待录制</span></div>'
    card.querySelector('code').textContent = id
    const copy = card.querySelector('button')
    copy.onclick = async () => {
      try {
        await navigator.clipboard.writeText(id)
        copy.textContent = '已复制'
      } catch {
        window.getSelection()?.selectAllChildren(card.querySelector('code'))
        copy.textContent = '请手动复制'
      }
    }
    const link = card.querySelector('a')
    const status = card.querySelector('[role=status]')
    const anchor = target.closest('.result-actions') || target
    // Policy detail is for looking up an order only. Do not request any
    // recorder action or infer the current trace from this unrecorded page.
    if (location.pathname === '/m/policy/detail') {
      link.href = 'http://127.0.0.1:4183/?' + new URLSearchParams({ orderId: id })
      status.textContent = '本页不录制'
      anchor.after(card)
      return
    }
    // Let the result paint before asking the existing API to seal the tail.
    await wait(1000)
    const api = window.H5Replay
    for (let i = 0; i < 40 && api?.getStatus().recording === 'loading'; i++) await wait(200)
    const state = api?.getStatus()
    if (state?.recording !== 'recording' || state.orderId !== id) {
      anchor.after(card)
      status.textContent = '请检查录制配置'
      return
    }
    // This insertion gives the last document a visible duration even when
    // the tester does not tap again. Never append synthetic recorder events.
    if (!anchor.isConnected) return
    anchor.after(card)
    await wait(60)
    const { queued, pendingBatches } = await api.flush()
    link.href = 'http://127.0.0.1:4183/?' + new URLSearchParams({ orderId: id, traceId: state.traceId })
    for (let i = 0; i < 40; i++) {
      const s = api.getStatus()
      if (s.traceId !== state.traceId) return
      if (s.upload === 'blocked') {
        status.textContent = '上报受阻'
        return
      }
      if (!s.pendingBatches) {
        status.textContent = !s.lastErrorCode && (queued || pendingBatches) ? '本批已确认' : '请核对记录'
        return
      }
      status.textContent = '等待上报'
      await wait(200)
    }
  }
})()
