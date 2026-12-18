import { expect, it } from 'vitest'
import { draftFrom, prepare, parseTools } from './manifest'

const schema = {
  type: 'object',
  properties: { q: { type: 'string' } },
  required: ['q'],
  additionalProperties: false,
}
const tool = { name: 'lookup', description: '查找', inputSchema: schema }
const remote = prepare(
  {
    ...draftFrom(null),
    mode: 'remote',
    address: 'hooks.internal:9443',
    version: 'v1',
    source: JSON.stringify([tool]),
    memory: true,
    sandbox: true,
  },
  null,
)

it('preserves the binding and tools across edits', () => {
  const form = draftFrom(remote)
  expect(prepare(form, remote)).toEqual(remote)
  const local = prepare({ ...form, mode: 'local' }, remote)
  expect(local).toMatchObject({
    localHooks: true,
    hookAddress: null,
    serviceVersion: null,
    tools: [tool],
  })
  expect(prepare({ ...form, mode: 'default' }, remote)).toEqual({
    config: { model: 'default', enableMemoryProposals: true, sandboxShell: true, systemPrompt: '' },
    localHooks: false,
    hookAddress: null,
    serviceVersion: null,
    tools: [],
  })
})
it.each(['', 'hooks', 'https://hooks:9443', 'host:0', 'host:65536', 'hooks:9443/path'])(
  'rejects invalid target %s',
  (address) => {
    expect(() => prepare({ ...draftFrom(remote), address }, remote)).toThrow()
  },
)
it.each(['sandbox_shell', 'propose_memory', 'lookup', 'invalid name'])(
  'blocks reserved, duplicate and malformed names %s',
  (name) => {
    expect(() => parseTools(JSON.stringify([tool, { ...tool, name }]))).toThrow()
  },
)
it.each([
  { required: ['missing'] },
  { properties: { q: { type: 'object' } } },
  { additionalProperties: true },
  { properties: { q: { type: 'string', enum: ['a'] } } },
])('blocks schema unsupported by the backend', (patch) => {
  expect(() => parseTools(JSON.stringify([{ ...tool, inputSchema: { ...schema, ...patch } }]))).toThrow()
})
it('does not send undeclared fields in a tool manifest', () => {
  expect(() => parseTools(JSON.stringify([{ ...tool, token: 'not-a-field' }]))).toThrow()
  expect(parseTools(' ')).toEqual([])
})
