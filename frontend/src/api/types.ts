export interface Tool {
  name: string
  description: string
  inputSchema: Record<string, unknown>
}
export interface Manifest {
  config: {
    model: string | null
    systemPrompt: string | null
    enableMemoryProposals: boolean
    sandboxShell: boolean
  }
  tools: Tool[]
  localHooks: boolean
  hookAddress: string | null
  serviceVersion: string | null
}
export interface Agent {
  agentId: string
  departmentId: string
  name: string
  description: string | null
  status: string
  online: boolean
  releaseId: string | null
  manifest: Manifest | null
  updatedAt: string
  maxToolSteps: number
}
export interface Session {
  conversationId: string
  agentId: string
  userId: string
  scope: string
  scopeLabel: string
  updateTime: string
  messages: { role: string; content: string }[]
}
export interface Registry {
  agents: Agent[]
  recentSessions: Session[]
  auditLogs: {
    id: string
    action: string
    actor: string
    targetType: string
    targetId: string
    detail: string
    createTime: string
  }[]
}
export interface Health {
  status: string
  keelPort: number
  grpcPort: number
  memoryStatus: string
  onlineAgents: number
}
export interface Release {
  releaseId: string
  environment: string
  status: string
  serviceVersion: string | null
  active: boolean
  error: string | null
  agentIds: string[]
}
export interface Run {
  generation: number
  conversationId: string
  requestId: string
  scope: string
  label: string
  question: string
  answer: string
  inputBytes: number
  dropped: number
  toolCalls: number
  proposal?: Proposal | null
  revision: number
}
export interface Overview {
  scopes: { scope: string; label: string; revision: number; factCount: number; runCount: number }[]
  runs: Run[]
}
export interface Fact {
  key: string
  value: string
}
export interface Proposal extends Fact {
  conversationId: string
  requestId: string
  revision: number
}
export interface Memory {
  scope: string
  label: string
  revision: number
  facts: Fact[]
  pendingProposals: Proposal[]
}

export const registry = '/admin/registry'
export const agentState = (a: Agent) =>
  a.status !== 'ENABLED' ? 'disabled' : !a.releaseId ? 'draft' : a.online ? 'ready' : 'offline'
export const agentLabels = { ready: '已发布', draft: '未发布', disabled: '已停用', offline: '未就绪' }
export const binding = (m: Manifest | null) =>
  !m ? '—' : m.localHooks ? '同 JVM' : m.hookAddress ? '远程 Hook' : '默认配置'
