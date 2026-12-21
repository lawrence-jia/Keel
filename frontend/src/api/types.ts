export interface Agent {
  agentId: string
  departmentId: string
  name: string
  description: string | null
  hookAddress: string | null
  createdAt: string
}
export interface Session {
  conversationId: string
  agentId: string
  userId: string
  scope: string
  scopeLabel: string
  updateTime: string
}
export interface Registry {
  maxQueryChars?: number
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
