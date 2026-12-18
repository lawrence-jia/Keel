import type { Manifest, Tool } from '../../api/types'

export type Mode = 'default' | 'local' | 'remote'
export const modes = { default: '默认配置', local: '同 JVM', remote: '远程 Hook' }
const validId = /^[a-zA-Z0-9_-][a-zA-Z0-9_.-]{0,63}$/
const object = (v: unknown): v is Record<string, unknown> =>
  !!v && typeof v === 'object' && !Array.isArray(v)

function checkSchema(schema: unknown) {
  if (!object(schema) || schema.type !== 'object' || !object(schema.properties)) return false
  const props = schema.properties
  if (
    Object.keys(schema).some(
      (k) => !['type', 'properties', 'description', 'required', 'additionalProperties'].includes(k),
    )
  )
    return false
  if ('additionalProperties' in schema && schema.additionalProperties !== false) return false
  if (
    'required' in schema &&
    (!Array.isArray(schema.required) ||
      schema.required.some((k) => typeof k !== 'string' || !Object.hasOwn(props, k)))
  )
    return false
  return Object.values(props).every(
    (p) =>
      object(p) &&
      Object.keys(p).every((k) => k === 'type' || k === 'description') &&
      typeof p.type === 'string' &&
      ['string', 'integer', 'number', 'boolean'].includes(p.type),
  )
}
export function parseTools(source: string): Tool[] {
  if (!source.trim()) return []
  let items: unknown
  try {
    items = JSON.parse(source)
  } catch {
    throw Error('工具声明必须是有效的 JSON。')
  }
  if (!Array.isArray(items)) throw Error('请使用 JSON 数组声明工具。')
  const names = new Set(['propose_memory', 'sandbox_shell'])
  return items.map((item, i) => {
    const label = '第 ' + (i + 1) + ' 个工具'
    if (
      !object(item) ||
      Object.keys(item).some((k) => !['name', 'description', 'inputSchema'].includes(k))
    )
      throw Error(label + ' 只接受 name、description 和 inputSchema。')
    const { name, description, inputSchema } = item
    if (
      typeof name !== 'string' ||
      !validId.test(name) ||
      typeof description !== 'string' ||
      !description.trim()
    )
      throw Error(label + ' 的名称或描述无效。')
    if (names.has(name)) throw Error('工具名称重复或由基座保留：' + name)
    if (!object(inputSchema) || !checkSchema(inputSchema))
      throw Error(name + ' 的 inputSchema 无效，请使用仅含标量属性的 object。')
    names.add(name)
    return { name, description, inputSchema }
  })
}

export type Draft = {
  mode: Mode
  address: string
  version: string
  source: string
  prompt: string
  memory: boolean
  sandbox: boolean
}
export function draftFrom(m: Manifest | null): Draft {
  return {
    mode: m?.localHooks ? 'local' : m?.hookAddress ? 'remote' : 'default',
    address: m?.hookAddress ?? '',
    version: m?.serviceVersion ?? '',
    source: m?.tools.length ? JSON.stringify(m.tools, null, 2) : '',
    prompt: m?.config.systemPrompt ?? '',
    memory: !!m?.config.enableMemoryProposals,
    sandbox: !!m?.config.sandboxShell,
  }
}
export function prepare(d: Draft, current: Manifest | null): Manifest {
  const remote = d.mode === 'remote'
  const hookAddress = remote ? d.address.trim() : null,
    serviceVersion = remote ? d.version.trim() : null
  if (remote) {
    const port = Number(hookAddress?.split(':')[1])
    if (!/^[a-zA-Z0-9.-]{1,253}:[0-9]{1,5}$/.test(hookAddress || '') || port < 1 || port > 65535)
      throw Error('请输入服务名和有效端口，例如 hooks.internal:9443。')
    if (!validId.test(serviceVersion || ''))
      throw Error('请输入有效服务版本，最多 64 位，不能以点开头。')
  }
  return {
    config: {
      systemPrompt: d.prompt,
      model: d.mode === 'default' ? 'default' : (current?.config.model ?? null),
      enableMemoryProposals: d.memory,
      sandboxShell: d.sandbox,
    },
    localHooks: d.mode === 'local',
    hookAddress,
    serviceVersion,
    tools: d.mode === 'default' ? [] : parseTools(d.source),
  }
}
