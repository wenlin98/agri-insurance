// Local Playwright journey. Use a fresh mobile page connected to the project's
// H2 demo backend with DEMO_ENABLED=true. Only the real UI submits requests.
import assert from 'node:assert/strict'

export async function journey(page, checkpoint = async () => {}) {
  const entry = new URL(page.url())
  assert.equal(entry.hostname, '127.0.0.1', '仅允许在本机模拟环境运行')
  assert.ok(['/', '/m/product/detail'].includes(entry.pathname), '请从投保产品页开始')
  assert.ok(!entry.searchParams.get('token') || entry.searchParams.get('token') === 'demo-authorized')
  assert.ok(
    (!entry.searchParams.has('contractNo') && !entry.searchParams.has('name')) ||
      (/^REPLAY-TEST-[0-9a-f-]{36}$/.test(entry.searchParams.get('contractNo')) &&
        entry.searchParams.get('name') === '测试用户'),
    '仅使用新建的虚构订单',
  )
  const find = (selector) => page.locator(selector)
  const wait = (ms) => page.waitForTimeout(ms)
  const visible = async (selector) => {
    await find(selector + ', [role="alert"]')
      .first()
      .waitFor({ state: 'visible', timeout: 15000 })
    if (await find('[role="alert"]').isVisible()) throw Error(await find('[role="alert"]').innerText())
    assert.equal(new URL(page.url()).origin, entry.origin)
  }
  const mark = async (name) => {
    await wait(500)
    await checkpoint(name)
    await wait(400)
  }
  const tap = (selector) => find(selector).tap({ timeout: 10000 })
  const center = async (locator) => {
    await locator.evaluate((element) => element.scrollIntoView({ block: 'center', behavior: 'smooth' }))
    await wait(750)
  }
  const read = async (selector, button) => {
    const area = find(selector)
    await area.waitFor({ state: 'visible' })
    for (const fraction of [0.45, 1]) {
      await area.evaluate(
        (el, f) => el.scrollTo({ top: el.scrollHeight * f, behavior: 'smooth' }),
        fraction,
      )
      await wait(850)
    }
    await find(button + ':enabled').waitFor({ state: 'visible', timeout: 10000 })
    await tap(button)
  }

  await visible('#v-detail')
  if (await find('.welcome-scroll').isVisible()) await read('.welcome-scroll', '.recall-ft button')
  await mark('product')
  await tap('#v-detail .btn-main')
  await visible('.cust-sheet')
  const customer = find('.cust-sheet input[placeholder="请输入姓名或企业名称"]')
  if (await customer.isEditable()) await customer.fill('测试用户')
  else assert.equal(await customer.inputValue(), '测试用户')
  await find('.cust-sheet input[placeholder="请输入证件号码"]').fill('000000000000000000')
  await find('.cust-sheet input[placeholder="请输入手机号"]').fill('10000000000')
  await mark('customer')
  await tap('.cust-go')

  await visible('#v-apply')
  const applyUrl = new URL(page.url())
  assert.equal(applyUrl.pathname, '/m/order/apply')
  const orderId = applyUrl.searchParams.get('orderId')
  assert.match(orderId, /^[0-9a-f-]{36}$/)
  await mark('apply')

  const device = page.getByPlaceholder('请输入设备名称')
  if (await device.isVisible()) {
    await center(device)
    await device.fill('模拟轮式拖拉机')
    const contract = page.getByPlaceholder('请输入融资合同号')
    await center(contract)
    await contract.fill('MOCK-' + orderId.slice(0, 12))
  }
  await center(find('#sec-term'))
  await find('#sec-term input[type=date]').fill('2026-08-01')
  await find('#sec-term select').selectOption('3')
  assert.equal(await find('.portal-term-end').innerText(), '2029-07-31')
  await mark('subject')
  await center(find('#sec-plan .portal-plan-grid').first())
  const plans = find('#sec-plan .portal-plan-grid').first().locator('button')
  if ((await plans.count()) > 1) await plans.nth(1).tap()
  await mark('plan')

  await center(find('#sec-contact'))
  const mobile = find('#sec-contact input[placeholder="请输入手机号"]')
  if (!(await mobile.inputValue())) await mobile.fill('10000000000')
  const sent = page.waitForResponse(
    (res) => new URL(res.url()).pathname === '/api/v1/orders/' + orderId + '/verification-codes',
  )
  await tap('#sec-contact .code-btn')
  assert.ok((await sent).ok(), '模拟验证码请求失败')
  await page.getByPlaceholder('6 位验证码').fill('123456')
  const docs = find('.agree-line a')
  assert.ok(await docs.count(), '必须至少有一份阅读材料')
  await docs.first().tap()
  await visible('.reading-content')
  await mark('materials')
  const count = await find('.reading-tab').count()
  for (let i = 0; i < count; i++) {
    await find('.reading-tab[aria-selected="true"]').waitFor()
    await read('.reading-content', '.reading-next')
  }
  await find('.reading-content').waitFor({ state: 'hidden' })
  assert.ok(await find('.agree-line input').isChecked())
  await mark('confirmed')
  await tap('#v-apply .btn-main')

  await visible('.result-actions button')
  const resultURL = new URL(page.url())
  assert.equal(resultURL.pathname, '/m/order/payment-success')
  assert.equal(resultURL.searchParams.get('orderId'), orderId)
  assert.equal(await find('.result-actions button').innerText(), '模拟承保回调')
  await mark('success')
  await tap('.result-actions button')
  await visible('.result-actions a')
  assert.match(await find('.result-hero h1').innerText(), /已模拟承保/)
  const policyNo = await find('.result-row b').first().innerText()
  assert.ok(policyNo && policyNo !== '待生成')
  await mark('issued')
  await tap('.result-actions a')

  await visible('.policy-banner')
  const policyURL = new URL(page.url())
  assert.equal(policyURL.pathname, '/m/policy/detail')
  assert.equal(policyURL.searchParams.get('orderId'), orderId)
  assert.equal(await find('.policy-banner p').innerText(), '保单号 ' + policyNo)
  await mark('policy')
  return { orderId, policyNo }
}
