import { mount } from '@vue/test-utils'
import { expect, it } from 'vitest'
import ReasoningPart from './ReasoningPart.vue'

it('keeps interrupted thoughts available and opens them from the beginning', async () => {
  const panel = mount(ReasoningPart, { props: { status: 'streaming', text: '第一行' } })
  const viewport = panel.get<HTMLElement>('.reasoning-text')
  Object.defineProperty(viewport.element, 'scrollHeight', { value: 260 })
  await panel.setProps({ text: '第一行\n刚收到的内容' })
  expect(viewport.element.scrollTop).toBe(260)
  await panel.setProps({ status: 'interrupted' })
  expect(panel.get('.reasoning-fold').element.hasAttribute('inert')).toBe(true)
  const button = panel.get('button')
  expect(button.text()).toBe('思考已中断')
  await button.trigger('click')
  expect(panel.get('.reasoning-fold').element.hasAttribute('inert')).toBe(false)
  expect(viewport.text()).toContain('刚收到的内容')
  expect(viewport.element.scrollTop).toBe(0)
  panel.unmount()
})
