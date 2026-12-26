<template>
  <aside class="agent-history flex h-full min-h-0 flex-col" :class="{ 'workbench-theme': isWorkbench, 'wb-session-list': isWorkbench }" :aria-label="t('workbench')">
    <template v-if="isWorkbench">
      <svg class="wb-sr-only" aria-hidden="true" focusable="false">
        <defs>
          <linearGradient id="nxSbActiveGrad" gradientUnits="userSpaceOnUse" x1="5" x2="27" y1="3" y2="27">
            <stop stop-color="#f472b6" />
            <stop offset="0.55" stop-color="#d946ef" />
            <stop offset="1" stop-color="#9333ea" />
          </linearGradient>
        </defs>
      </svg>

      <!-- Top Search + ⌘K + Collapse + 4 Unified Filter Tabs -->
      <div class="wb-fused-top">
        <div class="wb-search-row">
          <div class="wb-session-search">
            <svg class="wb-search-icon" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.8" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true">
              <circle cx="11" cy="11" r="7" />
              <path d="m20 20-3.5-3.5" />
            </svg>
            <input ref="searchInput" v-model="searchQuery" type="search" autocomplete="off" aria-keyshortcuts="Meta+K Control+K" :placeholder="$t('agent.history.search')" :aria-label="t('loadedSearch')" />
            <button v-if="searchQuery" type="button" class="wb-search-clear" :title="$t('palette.clear')" :aria-label="$t('palette.clear')" @click="searchQuery = ''; focusSearch()">×</button>
            <kbd v-else class="wb-search-kbd" aria-hidden="true">{{ modifier }}K</kbd>
          </div>
          <button v-if="!isMobile" type="button" class="wb-collapse-btn" :title="$t('leftPanel.collapseList')" :aria-label="$t('leftPanel.collapseList')" @click="toggleList">
            <svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.7" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true">
              <rect x="3" y="4" width="18" height="16" rx="2" />
              <path d="M9 4v16" />
            </svg>
          </button>
        </div>

        <div role="tablist" :aria-label="t('moduleFilter')" class="wb-fuse-tabs">
          <button
            v-for="tab in filterTabs"
            :key="tab.key"
            type="button"
            role="tab"
            class="wb-fuse-tab"
            :class="{ 'is-active': sectionView === tab.key }"
            :aria-selected="String(sectionView === tab.key)"
            :data-filter="tab.key"
            @click="sectionView = tab.key"
          >{{ tab.label }}</button>
        </div>
      </div>

      <p v-if="feedback" class="wb-sidebar-feedback" role="status">{{ feedback }}</p>

      <div class="wb-sidebar-scroll">
        <!-- MODULE 1: 本轮运行 & 真实热力图 (64格 all / 32格 pulse + 只读步骤与历史) -->
        <section v-show="sectionView === 'all' || sectionView === 'pulse'" data-module="pulse" class="wb-fused-module" :aria-label="t('telemetry')">
          <article class="wb-run-group wb-pulse-surface">
            <div class="wb-pulse-head">
              <span class="wb-pulse-status">
                <span class="wb-pulse-dot" :class="runStatusTone" aria-hidden="true"></span>
                <span>{{ telemetry.isInspectingHistory ? t('historyRunInspect') : t('telemetry') }} · {{ t('state.' + activeRunStatus) }}</span>
              </span>
              <button type="button" class="wb-pulse-model" :title="modelLabel || t('modelUnknown')" @click="openAction('providers')">{{ modelLabel || t('modelUnknown') }}</button>
            </div>

            <div class="wb-pulse-latency">
              <span class="wb-pulse-ms">{{ latency != null ? `${latency.toLocaleString()}ms` : t('unwiredShort') }}</span>
              <span class="wb-pulse-sub">{{ latency != null ? t('latestModelCallLatency', { ms: latency.toLocaleString() }) : telemetrySub }}</span>
            </div>

            <div v-if="telemetry.hasSamples" class="wb-heatmap-block">
              <div class="wb-heatmap-grid" :data-heatmap-capacity="telemetry.capacity" role="img" :aria-label="t('heatmapAria', { count: telemetry.sampleCount, capacity: telemetry.capacity })">
                <span v-for="cell in telemetry.cells" :key="cell.index" class="wb-hm-cell" :class="`is-lvl-${cell.level}`" :title="cell.filled ? `${cell.ms}ms${cell.model ? ' · ' + cell.model : ''}` : ''"></span>
              </div>
              <p class="wb-heatmap-caption">
                {{ telemetry.hasDistribution ? t('heatmapSummary', { count: telemetry.sampleCount, capacity: telemetry.capacity, min: telemetry.minMs, max: telemetry.maxMs }) : t('heatmapSingleSample') }}
              </p>
            </div>
            <p v-else class="wb-heatmap-empty" role="status">{{ t('heatmapEmpty') }}</p>

            <div class="wb-pulse-metrics">
              <div class="wb-pulse-metric">
                <span class="wb-metric-label">{{ t('lastInput') }}</span>
                <span class="wb-metric-val">
                  <span>{{ usageDisplayText }}</span>
                  <svg v-if="telemetry.tokenSparkline" class="wb-spark-svg" viewBox="0 0 40 12" fill="none" stroke="currentColor" stroke-width="1.6" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true"><path :d="telemetry.tokenSparkline" /></svg>
                </span>
              </div>
              <div class="wb-pulse-metric is-end">
                <span class="wb-metric-label">{{ t('workspace') }}</span>
                <span class="wb-metric-val">
                  <svg v-if="telemetry.latencySparkline" class="wb-spark-svg" viewBox="0 0 40 12" fill="none" stroke="currentColor" stroke-width="1.6" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true"><path :d="telemetry.latencySparkline" /></svg>
                  <span>{{ t('loadedCount', { n: loadedFiles.length + loadedTasks.length }) }}</span>
                </span>
              </div>
            </div>

            <div v-if="selectedRunKbLabel || kbSources.length" class="wb-pulse-kb">
              <span class="wb-pulse-kb-name">{{ selectedRunKbLabel || $t('agent.knowledge.selectorNone') }}</span>
              <span v-if="kbSources.length" class="wb-pulse-kb-src">{{ t('kbSources', kbSources.length) }}</span>
            </div>
          </article>

          <div v-if="sectionView === 'pulse'" data-pulse-detail class="wb-pulse-detail">
            <div v-if="telemetry.isInspectingHistory" class="wb-pulse-readonly-bar" role="status">
              <span>{{ t('inspectingHistoryReadonly') }}</span>
              <button type="button" class="wb-pulse-reset-btn" @click="selectedRunKey = null">{{ t('backToLatestRun') }}</button>
            </div>

            <div class="wb-pulse-section">
              <div class="wb-module-head">
                <h2>{{ t('runSteps') }}</h2>
                <span class="wb-module-count">{{ t('stepCount', { n: selectedRunSteps.length }) }}</span>
              </div>
              <div v-if="selectedRunSteps.length" class="wb-step-card">
                <div class="wb-step-list">
                  <div v-for="step in selectedRunSteps" :key="step.key" class="wb-step-item">
                    <span class="wb-step-dot" :class="stepDotClass(step)" aria-hidden="true"></span>
                    <span class="wb-step-copy">
                      <span class="wb-step-title">{{ stepDisplayTitle(step) }}</span>
                      <span v-if="stepMetaText(step)" class="wb-step-meta">{{ stepMetaText(step) }}</span>
                    </span>
                    <span class="wb-step-ms">{{ step.ms != null ? `${step.ms.toLocaleString()}ms` : t('unwiredShort') }}</span>
                  </div>
                </div>
              </div>
              <p v-else class="wb-sidebar-empty" role="status">{{ selectedRun && !selectedRun.hasTrace ? t('noTraceForRun') : t('noStepsYet') }}</p>
            </div>

            <div class="wb-pulse-section">
              <div class="wb-module-head">
                <h2>{{ t('recentRuns') }}</h2>
                <span class="wb-module-count">{{ t('recordedRunsCount', { n: telemetry.runCount }) }}</span>
              </div>
              <div v-if="telemetry.runs.length" class="wb-run-history-list" role="listbox" :aria-label="t('recentRuns')">
                <button
                  v-for="item in telemetry.runs"
                  :key="item.key"
                  type="button"
                  role="option"
                  class="wb-run-history-item"
                  :class="{ 'is-selected': selectedRun?.key === item.key }"
                  :aria-selected="String(selectedRun?.key === item.key)"
                  @click="selectHistoryRun(item.key)"
                >
                  <span class="wb-run-history-left">
                    <span class="wb-pulse-dot" :class="statusToneOf(item.status)" aria-hidden="true"></span>
                    <time v-if="item.recordedAt" class="wb-run-history-time" :datetime="item.recordedAt">{{ formatRunClock(item.recordedAt) }}</time>
                    <span v-else class="wb-run-history-time">{{ t('unwiredShort') }}</span>
                    <span class="wb-run-history-model">{{ item.model || t('modelUnknown') }}</span>
                  </span>
                  <span class="wb-run-history-right">
                    <span class="wb-run-history-tok">{{ formatCompactTokens(item.usage) }}</span>
                    <span class="wb-run-history-ms">{{ item.latestModelMs != null ? `${item.latestModelMs.toLocaleString()}ms` : t('unwiredShort') }}</span>
                  </span>
                </button>
              </div>
              <p v-else class="wb-sidebar-empty" role="status">
                {{ telemetry.transportFailedCount > 0 ? t('transportFailedNoRun', { n: telemetry.transportFailedCount }) : telemetry.legacySnapshotCount > 0 ? t('legacySnapshotsNoTrace', { n: telemetry.legacySnapshotCount }) : t('noRunsRecorded') }}
              </p>
            </div>
          </div>
        </section>
        <!-- MODULE 2: 智能体会话树 (Main 真实层级 rootSessions/childrenOf/pendingFor/orphan + 融合 DOM) -->
        <section v-show="sectionView === 'all' || sectionView === 'quire'" data-module="quire" data-purpose="bots-section" class="wb-fused-module wb-quire-module" :class="{ 'is-sessions-focus': sectionView === 'quire' }" :aria-label="t('agentSessions')">
          <div class="wb-module-head" :title="`${t('sessionsBoundary')} ${t('spacesBoundary')}`">
            <span class="wb-module-title">
              <svg class="wb-quire-star" viewBox="0 0 32 32" fill="currentColor" aria-hidden="true">
                <rect x="14.7" y="2" width="2.6" height="9" rx="1.3" /><rect x="14.7" y="21" width="2.6" height="9" rx="1.3" />
                <rect x="14.7" y="2" width="2.6" height="9" rx="1.3" transform="rotate(45 16 16)" /><rect x="14.7" y="21" width="2.6" height="9" rx="1.3" transform="rotate(45 16 16)" />
                <rect x="14.7" y="2" width="2.6" height="9" rx="1.3" transform="rotate(90 16 16)" /><rect x="14.7" y="21" width="2.6" height="9" rx="1.3" transform="rotate(90 16 16)" />
                <rect x="14.7" y="2" width="2.6" height="9" rx="1.3" transform="rotate(135 16 16)" /><rect x="14.7" y="21" width="2.6" height="9" rx="1.3" transform="rotate(135 16 16)" />
              </svg>
              <h2>{{ t('agentSessions') }}</h2>
            </span>
            <span class="wb-module-meta">
              <span v-if="agentStore.streaming" class="wb-heading-status live" role="status">
                <span class="wb-live-dot" aria-hidden="true"></span>
                <span>{{ t('oneRunning') }}</span>
              </span>
              <span v-else class="wb-module-count">{{ $t('agent.history.count', { n: agentStore.sessions.length }) }}</span>
              <button type="button" class="wb-new-session-btn" data-new-root :disabled="newDisabled" :aria-label="$t('agent.history.newRoot')" :title="`${$t('agent.history.newRoot')} (${modifier}N)`" @click="onNewRoot">
                <svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true"><path d="M12 5v14M5 12h14" /></svg>
              </button>
            </span>
          </div>

          <div class="wb-agent-tree" :aria-label="t('agentGroupNotice')">
            <div v-if="pendingFor(null)" :key="'creating-' + creation.id" class="wb-creation-row" role="status" data-creating-root>
              <ParticleSphereLoader size="sm" decorative /><span>{{ t('creatingSession') }}</span>
            </div>
            <div v-for="root in rootSessions" :key="root.sessionId" class="wb-root-group" :data-root-session-id="root.sessionId">
              <div class="wb-tree-root" :class="{ 'is-selected': root.sessionId === currentRootId, current: root.sessionId === currentRootId, busy: creating || agentStore.switching }">
                <button type="button" class="wb-tree-root-select wb-active-select" :disabled="creating || agentStore.switching || deleting(root.sessionId)" :aria-current="root.sessionId === agentStore.sessionId ? 'true' : undefined" @click="onSelect(root.sessionId)">
                  <span class="wb-blob-avatar" aria-hidden="true">
                    <svg viewBox="0 0 32 32" fill="none"><defs><linearGradient :id="`nxSbActiveGrad-${root.sessionId}`" gradientUnits="userSpaceOnUse" x1="5" x2="27" y1="3" y2="27"><stop stop-color="#f472b6" /><stop offset="0.55" stop-color="#d946ef" /><stop offset="1" stop-color="#9333ea" /></linearGradient></defs><path d="M16 3C9.6 3 5.2 7.8 5.2 14.5c0 4.4 1.6 9.2 3.8 11.2 1.2 1.1 2.6-.3 3.8-1.1 1-.7 2-.7 3.2 0 1.2.7 2.2.7 3.2 0 1.2.8 2.6 2.2 3.8 1.1 2.2-2 3.8-6.8 3.8-11.2C26.8 7.8 22.4 3 16 3Z" :fill="`url(#nxSbActiveGrad-${root.sessionId})`" /><circle cx="12.8" cy="14" class="wb-blob-eye" r="1.5" /><circle cx="19.2" cy="14" class="wb-blob-eye" r="1.5" /></svg>
                  </span>
                  <span class="wb-tree-root-copy">
                    <span class="wb-session-title"><strong>{{ titleOf(root) }}</strong><time v-if="root.updatedAt" :datetime="root.updatedAt">{{ formatTime(root.updatedAt) }}</time></span>
                    <span class="wb-session-preview">{{ root.deletePending ? t('deletePending') : root.scopeUnavailable ? t('scopeUnavailable') : previewOf(root) || t('noPreview') }}</span>
                  </span>
                </button>
                <div class="wb-session-row-actions">
                  <button type="button" class="wb-row-icon" :disabled="newDisabled || deleting(root.sessionId)" :title="$t('agent.history.newChild')" :aria-label="$t('agent.history.newChild') + ': ' + titleOf(root)" @click.stop="onNewChild(root)"><span class="material-symbols-outlined" aria-hidden="true">add</span></button>
                  <button type="button" class="wb-row-icon" :disabled="creating || agentStore.switching || deleting(root.sessionId)" :title="$t('agent.history.rename')" :aria-label="$t('agent.history.rename') + ': ' + titleOf(root)" @click.stop="onRename(root)"><span class="material-symbols-outlined" aria-hidden="true">edit</span></button>
                  <button type="button" class="wb-row-icon" :disabled="creating || agentStore.switching || deleting(root.sessionId)" :aria-busy="deleting(root.sessionId) || undefined" :title="$t('common.delete')" :aria-label="$t('common.delete') + ': ' + titleOf(root)" @click.stop="onDelete(root)"><span class="material-symbols-outlined" aria-hidden="true">delete</span></button>
                </div>
                <button v-if="childrenOf(root.sessionId).length" type="button" class="wb-tree-toggle" :class="{ 'is-collapsed': !isRootExpanded(root.sessionId) }" :aria-expanded="String(isRootExpanded(root.sessionId))" :aria-label="isRootExpanded(root.sessionId) ? t('collapseTree') : t('expandTree')" :title="isRootExpanded(root.sessionId) ? t('collapseTree') : t('expandTree')" @click.stop="toggleRootExpanded(root.sessionId)">
                  <svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true"><path d="m6 9 6 6 6-6" /></svg>
                </button>
              </div>
              <ul v-if="(childrenOf(root.sessionId).length && isRootExpanded(root.sessionId)) || pendingFor(root.sessionId)" class="wb-tree-children" :aria-label="$t('agent.history.childrenOf', { name: titleOf(root) })">
                <li v-for="{ session: s, depth } in childrenOf(root.sessionId)" :key="s.sessionId" :data-child-session-id="s.sessionId" :data-parent-session-id="s.parentSessionId" :data-origin-run-id="s.originRunId || undefined" :class="{ current: s.sessionId === agentStore.sessionId }" :style="{ marginInlineStart: (depth - 1) * 8 + 'px' }">
                  <button type="button" class="wb-session-select" :disabled="creating || agentStore.switching || deleting(s.sessionId)" :title="childSessionTooltip(s)" :aria-current="s.sessionId === agentStore.sessionId ? 'true' : undefined" @click="onSelect(s.sessionId)">
                    <span class="wb-session-title">
                      <svg class="wb-folder-icon" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.8" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true"><path d="M3 6a2 2 0 0 1 2-2h5l2 2h7a2 2 0 0 1 2 2v10a2 2 0 0 1-2 2H5a2 2 0 0 1-2-2V6z" /></svg>
                      <strong>{{ titleOf(s) }}</strong>
                      <time v-if="s.updatedAt" :datetime="s.updatedAt">{{ formatTime(s.updatedAt) }}</time>
                    </span>
                    <span v-if="childSessionPreviewText(s)" class="wb-sr-only">{{ childSessionPreviewText(s) }}</span>
                  </button>
                  <div class="wb-session-row-actions">
                    <button type="button" class="wb-row-icon" :disabled="creating || agentStore.switching || deleting(s.sessionId)" :title="$t('agent.history.rename')" :aria-label="$t('agent.history.rename') + ': ' + titleOf(s)" @click.stop="onRename(s)"><span class="material-symbols-outlined" aria-hidden="true">edit</span></button>
                    <button type="button" class="wb-row-icon" :disabled="creating || agentStore.switching || deleting(s.sessionId)" :aria-busy="deleting(s.sessionId) || undefined" :title="$t('common.delete')" :aria-label="$t('common.delete') + ': ' + titleOf(s)" @click.stop="onDelete(s)"><span class="material-symbols-outlined" aria-hidden="true">delete</span></button>
                  </div>
                </li>
                <li v-if="pendingFor(root.sessionId)" :key="'creating-' + creation.id" class="wb-creation-row" role="status" data-creating-child>
                  <ParticleSphereLoader size="sm" decorative /><span>{{ t('creatingSession') }}</span>
                </li>
              </ul>
            </div>
            <p v-if="orphanSessions.length" class="wb-sidebar-feedback" role="status">{{ $t('agent.history.hierarchyUnavailable') }}</p>
            <p v-if="!rootSessions.length && !pendingFor(null)" class="wb-sidebar-empty" role="status">{{ agentStore.sessionsLoading ? $t('common.loading') : hasSearchQuery ? $t('agent.history.noMatch') : $t('agent.history.empty') }}</p>
          </div>
        </section>

        <!-- MODULE 3: 工作区与外部终端 (Splice: 真实任务进度 + 唯一融合本机/远程外部终端) -->
        <section v-show="sectionView === 'all' || sectionView === 'splice'" data-module="splice" data-purpose="terminals-section" class="wb-fused-module wb-splice-module" :aria-label="t('workspaceAndTerminals')">
          <div class="wb-module-head">
            <h2>{{ t('workspaceAndTerminals') }}</h2>
            <span class="wb-online-badge" :class="{ 'is-online': terminalStore.onlineCount > 0 }">
              <span class="wb-online-dot" aria-hidden="true"></span>
              <span>{{ t('onlineCount', { n: terminalStore.onlineCount }) }}</span>
            </span>
          </div>

          <!-- Block 1: 会话工作区 -->
          <article class="wb-splice-block">
            <div class="wb-splice-row">
              <span class="wb-splice-title-wrap">
                <h3>{{ t('workspace') }}</h3>
                <span v-if="loadedTasks.length > 0" class="wb-online-dot is-online" aria-hidden="true"></span>
              </span>
              <button type="button" role="switch" class="wb-switch" :class="{ 'is-on': workspaceExpanded }" :aria-checked="String(workspaceExpanded)" :aria-label="t('toggleWorkspace')" @click="toggleWorkspaceSection">
                <span class="wb-switch-thumb" aria-hidden="true"></span>
              </button>
            </div>
            <div class="wb-splice-foot">
              <div class="wb-splice-icons">
                <button type="button" class="wb-splice-icon-btn is-terracotta" :disabled="!agentStore.sessionId" :title="`${t('files')} (${loadedFiles.length})`" :aria-label="t('files')" @click="openAction('files')">
                  <svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.8" stroke-linecap="round" aria-hidden="true"><path d="M12 2v20M2 12h20M4.9 4.9l14.2 14.2M19.1 4.9 4.9 19.1" /></svg>
                </button>
                <span class="wb-splice-sep" aria-hidden="true">›</span>
                <button type="button" class="wb-splice-icon-btn" :disabled="!agentStore.sessionId" :title="`${t('tasks')} (${completedTasks}/${loadedTasks.length})`" :aria-label="t('tasks')" @click="openAction('tasks')">
                  <svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.8" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true"><circle cx="12" cy="12" r="9" /><path d="m9 12 2 2 4-4" /></svg>
                </button>
              </div>
              <button type="button" class="wb-splice-summary-btn" :aria-expanded="String(workspaceExpanded)" @click="toggleWorkspaceSection">
                <span class="wb-splice-stat" :title="workspaceKbSelectionText || undefined">{{ t('workspaceSummary', { files: loadedFiles.length, done: completedTasks, total: loadedTasks.length }) }}{{ workspaceKbSelectionText ? ' · ' + workspaceKbSelectionText : '' }}</span>
              </button>
            </div>
            <div v-if="sectionView === 'splice' || loadedTasks.length > 0" class="wb-progress-track" role="progressbar" :aria-valuenow="taskProgressPct" aria-valuemin="0" aria-valuemax="100" :aria-label="loadedTasks.length > 0 ? t('taskProgressAria', { pct: taskProgressPct }) : t('taskProgressEmpty')">
              <div class="wb-progress-fill" :style="{ width: `${taskProgressPct}%` }"></div>
            </div>
            <div v-if="workspaceExpanded" class="wb-local-view" :class="{ grid: workspaceView === 'grid' }">
              <div class="wb-local-bar">
                <span>{{ t('tasks') }} · {{ t('taskState.' + taskFilter) }}</span>
                <span class="wb-local-bar-actions">
                  <button type="button" class="wb-mini-icon" :title="t(workspaceView === 'grid' ? 'listView' : 'gridView')" :aria-label="t(workspaceView === 'grid' ? 'listView' : 'gridView')" @click="workspaceView = workspaceView === 'grid' ? 'list' : 'grid'">
                    <svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.7" aria-hidden="true"><rect x="3" y="3" width="7" height="7" rx="1.5" /><rect x="14" y="3" width="7" height="7" rx="1.5" /><rect x="3" y="14" width="7" height="7" rx="1.5" /><rect x="14" y="14" width="7" height="7" rx="1.5" /></svg>
                  </button>
                  <button type="button" class="wb-mini-icon" :title="t('filter') + ': ' + t('taskState.' + taskFilter)" :aria-label="t('filter')" @click="cycleTaskFilter">
                    <svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.8" aria-hidden="true"><path d="M3 4.5h14.25M3 9h9.75M3 13.5h5.25" stroke-linecap="round" /></svg>
                  </button>
                </span>
              </div>
              <button v-for="task in visibleTasks" :key="task.id" type="button" class="wb-workspace-item" @click="openAction('tasks')">
                <span class="material-symbols-outlined" aria-hidden="true">{{ task.status === 'done' ? 'check_circle' : task.status === 'pending' ? 'radio_button_unchecked' : 'help_outline' }}</span>
                <span><strong>{{ task.title }}</strong><small>{{ taskStateLabel(task.status) }}</small></span>
              </button>
              <p v-if="!visibleTasks.length" class="wb-sidebar-empty">{{ t('noTasks') }}</p>
              <h4>{{ t('files') }}</h4>
              <button v-for="file in visibleFiles" :key="file.id" type="button" class="wb-workspace-item" @click="openAction('files')">
                <span class="material-symbols-outlined" aria-hidden="true">draft</span>
                <span><strong>{{ file.fileName }}</strong><small>{{ t('loadedFile') }}</small></span>
              </button>
              <p v-if="!visibleFiles.length" class="wb-sidebar-empty">{{ t('noFiles') }}</p>

              <h4>{{ t('workspaceCliSessions') }}</h4>
              <div v-if="terminalStore.liveLocalSessions.length" class="wb-ws-cli-list no-scrollbar">
                <div v-for="session in terminalStore.liveLocalSessions" :key="localSessionKey(session)" class="wb-workspace-item local-cli-workspace">
                  <div class="local-cli-ws-head">
                    <span class="wb-cli-product-tag">
                      <svg v-if="session.agentKind === 'claude-code'" class="wb-cli-svg" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" aria-hidden="true">
                        <path d="M12 2v20M2 12h20M4.9 4.9l14.2 14.2M19.1 4.9 4.9 19.1" />
                      </svg>
                      <svg v-else class="wb-cli-svg" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.9" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true">
                        <path d="m4 17 6-6-6-6M12 19h8" />
                      </svg>
                      <span>{{ localProductName(session.agentKind) }}</span>
                    </span>
                    <span class="wb-cli-state-chip">{{ t('observedTaskState.' + session.taskState) }}</span>
                  </div>
                  <code class="local-cli-ws-id" :title="session.sessionId">{{ session.sessionId }}</code>
                  <small class="local-cli-ws-cwd" :title="session.cwd || t('workspaceNotReported')">{{ session.cwd || t('workspaceNotReported') }}</small>
                  <small class="local-cli-ws-source">{{ t('localSessionSourceEvent', { source: session.source, event: session.event }) }}</small>
                  <small v-if="localSessionResumeReason(session)" class="local-cli-blocker">{{ t(localSessionResumeReason(session)) }}</small>
                  <el-button size="small" plain class="local-cli-open" :disabled="Boolean(localSessionResumeReason(session)) || terminalStore.localSessionOpening || terminalStore.localSetupBusy"
                    :title="localSessionResumeReason(session) ? t(localSessionResumeReason(session)) : localSessionOpenLabel(session)"
                    @click="openLocalSession(session)">{{ localSessionOpenLabel(session) }}</el-button>
                </div>
              </div>
            </div>
          </article>

          <!-- Block 2: 本机外部终端 (native-authorized live CLI sessions; never remote connector targets or process-only rows.) -->
          <article class="wb-splice-block" data-terminal-group="local">
            <div class="wb-splice-row">
              <span class="wb-splice-title-wrap">
                <h3>{{ t('localExternalTerminals') }}</h3>
                <span v-if="terminalStore.localLiveSessionCount" class="wb-count-pill">{{ t('targetCount', { n: terminalStore.localLiveSessionCount }) }}</span>
              </span>
              <button
                type="button"
                role="switch"
                class="wb-switch"
                :class="{ 'is-on': localTerminalExpanded }"
                :aria-checked="String(localTerminalExpanded)"
                :aria-label="t('toggleLocalTerminals')"
                :title="t('toggleLocalTerminals')"
                @click="toggleLocalTerminalSection"
              >
                <span class="wb-switch-thumb" aria-hidden="true"></span>
              </button>
            </div>

            <div class="wb-splice-foot">
              <div class="wb-splice-icons"><span class="wb-splice-icon-chip is-indigo" aria-hidden="true"><svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round"><path d="m4 17 6-6-6-6M12 19h8" /></svg></span></div>
              <span class="wb-splice-stat">{{ localTerminalStatusText }}</span>
            </div>
            <template v-if="localTerminalExpanded">
            <!-- Horizontal Product Switcher Strip (Real CLI Products Only: Claude Code, Pi CLI, Codex) -->
            <div class="wb-local-product-strip-wrap">
              <div
                ref="localProductStripRef"
                class="wb-local-product-strip"
                :class="{ 'is-dragging': terminalStripDragging === 'local' }"
                role="tablist"
                tabindex="0"
                :aria-label="t('localProductSelection')"
                @pointerdown="startTerminalStripDrag($event, 'local')"
                @pointermove="moveTerminalStripDrag"
                @pointerup="endTerminalStripDrag"
                @pointercancel="cancelTerminalStripDrag"
                @lostpointercapture="cancelTerminalStripDrag"
                @focusout="onTerminalStripBlur"
                @click.capture="onTerminalStripClick"
                @dragstart.prevent
              >
                <button
                  v-for="product in localObservationProducts"
                  :key="product.id"
                  type="button"
                  role="tab"
                  class="wb-local-product-pill"
                  :class="{ 'is-active': selectedLocalProduct === product.id, 'is-unsupported': terminalStore.localSetup.products?.[product.id]?.status === 'unsupported' }"
                  :aria-selected="String(selectedLocalProduct === product.id)"
                  :title="`${t(product.label)} · ${localProductStatus(product.id)}`"
                  @click="selectLocalProduct(product.id)"
                >
                  <svg v-if="product.id === 'claude-code'" class="wb-cli-svg" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" aria-hidden="true">
                    <path d="M12 2v20M2 12h20M4.9 4.9l14.2 14.2M19.1 4.9 4.9 19.1" />
                  </svg>
                  <svg v-else-if="product.id === 'pi-cli'" class="wb-cli-svg" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.9" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true">
                    <path d="M4 7h16M9 7v11M15 7v8a3 3 0 0 0 3 3" />
                  </svg>
                  <svg v-else class="wb-cli-svg" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true">
                    <path d="m4 17 6-6-6-6M12 19h8" />
                  </svg>
                  <span class="wb-local-product-name">{{ t(product.label) }}</span>
                  <span v-if="localProductSessionCount(product.id)" class="wb-local-product-count">{{ localProductSessionCount(product.id) }}</span>
                  <span class="wb-online-dot" :class="localProductDotClass(product.id)" aria-hidden="true"></span>
                </button>
              </div>
            </div>

            <!-- Selected Product / Local Observation Summary Row -->
            <div class="wb-local-detail-row">
              <span class="wb-local-detail-cmd" :title="selectedLocalDetailLeft">
                <button
                  v-if="selectedLocalProduct !== 'all'"
                  type="button"
                  class="wb-local-filter-reset"
                  @click="selectedLocalProduct = 'all'"
                >{{ t('showAllProducts') }}</button>
                <span class="wb-local-detail-cmd-text">{{ selectedLocalDetailLeft }}</span>
              </span>
              <span class="wb-local-detail-right">
                <span class="wb-local-detail-status" :title="selectedLocalDetailRight">{{ selectedLocalDetailRight }}</span>
                <button
                  type="button"
                  class="wb-local-config-toggle"
                  :aria-expanded="String(localAuthExpanded)"
                  @click="localConfigOpen = !localAuthExpanded"
                >
                  <span>{{ t('localAuthSettings') }}</span>
                  <svg class="wb-summary-chevron" :class="{ 'is-collapsed': !localAuthExpanded }" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true">
                    <path d="m6 9 6 6 6-6" />
                  </svg>
                </button>
              </span>
            </div>

            <div class="wb-local-obs-shell" data-purpose="local-session-observation">
              <!-- Explicit Native Authorization & Product Scope Panel -->
              <div v-if="localAuthExpanded" class="wb-local-auth-panel">
                <div class="wb-local-auth-head">
                  <strong>{{ t('localSessionObservation') }}</strong>
                  <span class="wb-local-state-pill">{{ t('localSetupState', { state: terminalStore.localSetup.status }) }}</span>
                </div>
                <p class="wb-local-consent-callout" role="status">{{ t('localNativeConsentReminder') }}</p>
                <div class="local-product-options" role="group" :aria-label="t('localProductSelection')">
                  <div v-for="product in localObservationProducts" :key="product.id" class="local-product-option-row" :class="{ 'is-unsupported': terminalStore.localSetup.products?.[product.id]?.status === 'unsupported' }">
                    <el-checkbox
                      :model-value="selectedLocalObservationProducts.includes(product.id)"
                      :disabled="terminalStore.localSetupBusy || terminalStore.localSetup.products?.[product.id]?.available === false"
                      @change="toggleLocalObservationProduct(product.id, $event)">
                      <span class="local-product-opt-name">{{ t(product.label) }}</span>
                      <span class="local-product-opt-status">{{ localProductStatus(product.id) }}</span>
                    </el-checkbox>
                  </div>
                </div>
                <div class="local-workspace-consent-row">
                  <el-checkbox v-model="localWorkspaceBinding" :disabled="terminalStore.localSetupBusy">
                    {{ t('localWorkspaceBindingConsent') }}
                  </el-checkbox>
                </div>
                <div class="local-workspace-consent-row">
                  <el-checkbox v-model="localTerminalFocus" :disabled="terminalStore.localSetupBusy">
                    {{ t('localTerminalFocusConsent') }}
                  </el-checkbox>
                </div>
                <div class="wb-splice-icons wb-local-auth-actions">
                  <el-button size="small" plain :disabled="terminalStore.localSetupBusy" @click="checkLocalObservation">{{ t('checkLocalObservation') }}</el-button>
                  <el-button size="small" plain class="is-primary-mono" :disabled="!canEnableLocalObservation || terminalStore.localSetupBusy" @click="enableLocalObservation">{{ t(enabledLocalProducts.length ? 'updateLocalObservationScope' : 'enableLocalObservation') }}</el-button>
                  <el-button size="small" plain :disabled="!canRevokeLocalObservation || terminalStore.localSetupBusy" @click="confirmRevokeLocalObservation([...enabledLocalProducts])">{{ t('revokeLocalObservation') }}</el-button>
                </div>
                <details class="wb-local-collapsible">
                  <summary>
                    <span>{{ t('localDiagnostics') }}</span>
                    <span class="wb-local-diag-tag">{{ t('localDiscoveryState', { state: terminalStore.localDiscovery.status }) }}</span>
                  </summary>
                  <div class="wb-local-collapsible-body">
                    <p role="status">{{ t('localDiscoveryState', { state: terminalStore.localDiscovery.status }) }}</p>
                    <p v-if="terminalStore.localSetup.nativeHelperStatus" role="status">{{ t('nativeHelperState', { state: terminalStore.localSetup.nativeHelperStatus }) }}</p>
                    <p v-if="terminalStore.localProductAction.status !== 'idle'" role="status">{{ t('localLastAction', { state: terminalStore.localProductAction.status }) }}</p>
                    <p>{{ t('localObserverActivation') }}</p>
                  </div>
                </details>
              </div>

              <p v-if="terminalStore.localDiscovery.observationErrors?.length" class="wb-local-error-banner" role="status">
                {{ t('localObservationErrors', { count: terminalStore.localDiscovery.observationErrors.length }) }}
                <span v-if="terminalStore.localDiscovery.observationErrors.some(error => error.code === 'LOCAL_SESSION_CODEX_VERSION_IDENTITY_UNVERIFIED')">{{ t('LOCAL_SESSION_CODEX_VERSION_IDENTITY_UNVERIFIED') }}</span>
              </p>

              <!-- Codex Dry-Run / Unsupported Honest Notice -->
              <p v-if="selectedLocalProduct === 'codex' && terminalStore.localSetup.products?.codex?.status === 'unsupported'" class="wb-local-boundary-note" role="status">
                {{ t('codexDryRunEmpty') }}
              </p>

              <!-- Verified Live Local CLI Sessions (Per-Session Cards + Collapsible Technical Details) -->
              <template v-else>
                <select v-if="observedLocalWorkspaces.length || selectedWorkspace" v-model="selectedWorkspace" :aria-label="t('allWorkspaces')">
                  <option value="">{{ t('allWorkspaces') }}</option>
                  <option v-if="selectedWorkspace && !observedLocalWorkspaces.some(dir => dir.cwd === selectedWorkspace)" :value="selectedWorkspace" disabled>{{ selectedWorkspace }}</option>
                  <option v-for="dir in observedLocalWorkspaces" :key="dir.cwd" :value="dir.cwd">{{ dir.cwd }}</option>
                </select>
                <p v-if="visibleLocalSessions.length" class="wb-local-boundary-note">{{ t('localResumeBoundary') }}</p>
                <ul v-if="visibleLocalSessions.length" class="wb-terminal-observed-sessions is-sessions">
                  <li v-for="session in visibleLocalSessions" :key="localSessionKey(session)" class="wb-local-session-card">
                    <div class="wb-local-session-head">
                      <span class="wb-cli-product-tag">
                        <svg v-if="session.agentKind === 'claude-code'" class="wb-cli-svg" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" aria-hidden="true">
                          <path d="M12 2v20M2 12h20M4.9 4.9l14.2 14.2M19.1 4.9 4.9 19.1" />
                        </svg>
                        <svg v-else class="wb-cli-svg" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.9" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true">
                          <path d="M4 7h16M9 7v11M15 7v8a3 3 0 0 0 3 3" />
                        </svg>
                        <strong>{{ localProductName(session.agentKind) }}</strong>
                      </span>
                      <span class="wb-cli-state-chip">
                        <span class="wb-online-dot is-online" aria-hidden="true"></span>
                        <span>{{ t('observedSessionState.' + session.lifecycle) }} · {{ t('observedTaskState.' + session.taskState) }}</span>
                      </span>
                    </div>

                    <div class="wb-local-session-id-row">
                      <code :title="session.sessionId">{{ session.sessionId }}</code>
                    </div>

                    <div class="wb-local-session-cwd" :title="session.cwd || t('workspaceNotReported')">
                      <svg class="wb-cli-svg" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.8" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true">
                        <path d="M3 6a2 2 0 0 1 2-2h5l2 2h7a2 2 0 0 1 2 2v10a2 2 0 0 1-2 2H5a2 2 0 0 1-2-2V6z" />
                      </svg>
                      <code>{{ session.cwd || t('workspaceNotReported') }}</code>
                    </div>

                    <p v-if="localSessionResumeReason(session)" class="local-cli-blocker" role="status">
                      <span>{{ t(localSessionResumeReason(session)) }}</span>
                      <button
                        v-if="['LOCAL_SESSION_WORKSPACE_CONSENT_REQUIRED', 'LOCAL_SESSION_TERMINAL_FOCUS_CONSENT_REQUIRED'].includes(localSessionResumeReason(session))"
                        type="button"
                        class="wb-local-inline-link"
                        @click="localConfigOpen = true"
                      >{{ t('openAuthSettings') }}</button>
                    </p>

                    <div class="wb-local-session-actions">
                      <el-button size="small" plain class="local-cli-open is-primary-mono" :disabled="Boolean(localSessionResumeReason(session)) || terminalStore.localSessionOpening || terminalStore.localSetupBusy"
                        :title="localSessionResumeReason(session) ? t(localSessionResumeReason(session)) : localSessionOpenLabel(session)"
                        @click="openLocalSession(session)">{{ localSessionOpenLabel(session) }}</el-button>
                    </div>

                    <details class="wb-local-collapsible wb-local-session-details">
                      <summary>
                        <span>{{ t('localSessionDetails') }}</span>
                        <span class="wb-local-diag-tag">{{ t('localSessionSourceEvent', { source: session.source, event: session.event }) }}</span>
                      </summary>
                      <div class="wb-local-collapsible-body">
                        <span>{{ t('localSessionProcessIdentity', { pid: session.processId, generation: session.lifecycleGeneration }) }}</span>
                        <code>{{ session.instanceId }}</code>
                        <span>{{ t('localSessionTimes', { startedAt: session.startedAt, observedAt: session.observedAt }) }}</span>
                        <span>{{ t('localSessionCapabilities', { capabilities: session.capabilities.join(', ') || t('noneReported') }) }}</span>
                      </div>
                    </details>
                  </li>
                </ul>
                <p v-else class="wb-sidebar-empty">{{ t('noObservedSessions') }}</p>
              </template>
            </div>
            <div v-if="terminalStore.localTargets.length" class="wb-local-connector-targets">
              <h4>{{ t('existingConnectorTargets') }}</h4>
            <div v-if="terminalStore.localTargets.length" class="wb-term-pills no-scrollbar" role="tablist" :aria-label="t('localExternalTerminals')">
              <button v-for="target in terminalStore.localTargets" :key="target.targetId" type="button" role="tab" class="wb-term-pill" :class="{ 'is-active': terminalStore.selectedTargetId === target.targetId }" :aria-selected="String(terminalStore.selectedTargetId === target.targetId)" @click="onSelectTerminalTarget(target, 'local')">
                <span class="wb-term-pill-name">{{ targetDisplayName(target) }}</span>
                <span class="wb-online-dot" :class="terminalDotClass(target)" aria-hidden="true"></span>
              </button>
            </div>
            <div v-if="terminalGuide === 'local' || (selectedLocalTarget && sectionView === 'splice')" class="wb-terminal-guide" role="status">
              <p>{{ localGuideText }}</p>
              <div v-if="selectedLocalTarget" class="wb-terminal-detail">
                <div class="wb-terminal-detail-head"><span class="wb-terminal-detail-cmd">{{ targetMetaLine(selectedLocalTarget) }}</span><span>{{ targetStateLabel(selectedLocalTarget) }}</span></div>
                <p v-if="selectedLocalTarget.unsupportedReason && selectedLocalTarget.unsupportedReason !== localGuideText">{{ selectedLocalTarget.unsupportedReason }}</p>
                <div v-if="terminalStore.selectedTargetId === selectedLocalTarget.targetId" class="wb-terminal-events">
                  <p v-if="terminalStore.eventsLoading">{{ t('checking') }}</p>
                  <p v-else-if="terminalStore.eventsError">{{ terminalStore.eventsError }}</p>
                  <p v-else-if="terminalStore.eventsGap">{{ t('terminalHistoryGap') }}</p>
                  <p v-for="ev in terminalStore.targetEvents.slice(-5)" :key="`${ev.cursor}:${ev.sequence}`" class="wb-terminal-ev-line"><span>{{ ev.type }}</span><span v-if="ev.text"> · {{ ev.text }}</span></p>
                </div>
              </div>
            </div>
            </div>
            </template>
          </article>

          <!-- Block 3: 远程终端 (location === 'remote') -->
          <article class="wb-splice-block" data-terminal-group="remote">
            <div class="wb-splice-row">
              <span class="wb-splice-title-wrap">
                <h3>{{ t('remoteTerminal') }}</h3>
                <span v-if="terminalStore.remoteTargets.length" class="wb-count-pill">{{ t('targetCount', { n: terminalStore.remoteTargets.length }) }}</span>
              </span>
              <span class="wb-remote-header-actions">
                <button type="button" class="wb-mini-icon" :disabled="terminalStore.loading" :title="t('refreshRemote')" :aria-label="t('refreshRemote')" @click="terminalStore.refresh()">↻</button>
                <button type="button" class="wb-remote-pair-btn" @click="openRemoteHostDialog">{{ t('pairRemoteHost') }}</button>
                <button type="button" role="switch" class="wb-switch" :class="{ 'is-on': remoteTerminalExpanded }" :aria-checked="String(remoteTerminalExpanded)" :aria-label="t('toggleRemoteTerminals')" :title="t('toggleRemoteTerminals')" @click="toggleRemoteTerminalSection">
                  <span class="wb-switch-thumb" aria-hidden="true"></span>
                </button>
              </span>
            </div>
            <div class="wb-splice-foot">
              <div class="wb-splice-icons"><span class="wb-splice-icon-chip is-sky" aria-hidden="true"><svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.8" stroke-linecap="round" stroke-linejoin="round"><rect x="2" y="3" width="20" height="14" rx="2" /><path d="M8 21h8M12 17v4" /></svg></span></div>
              <span class="wb-splice-stat wb-remote-stat" :title="remoteStatusText">{{ remoteStatusText }}</span>
            </div>
            <template v-if="remoteTerminalExpanded">
            <div v-if="terminalStore.remoteTargets.length" ref="remoteTerminalStripRef" class="wb-term-pills wb-remote-pills" :class="{ 'is-dragging': terminalStripDragging === 'remote' }" role="tablist" tabindex="0" :aria-label="t('remoteTerminal')"
              @pointerdown="startTerminalStripDrag($event, 'remote')" @pointermove="moveTerminalStripDrag" @pointerup="endTerminalStripDrag"
              @pointercancel="cancelTerminalStripDrag" @lostpointercapture="cancelTerminalStripDrag" @focusout="onTerminalStripBlur" @click.capture="onTerminalStripClick" @dragstart.prevent>
              <button v-for="target in terminalStore.remoteTargets" :key="target.targetId" type="button" role="tab" class="wb-term-pill" :class="{ 'is-active': terminalStore.selectedTargetId === target.targetId }" :aria-selected="String(terminalStore.selectedTargetId === target.targetId)" :title="`${targetDisplayName(target)} · ${targetStateLabel(target)}`" @click="onSelectTerminalTarget(target, 'remote')">
                <span class="wb-term-pill-name">{{ targetDisplayName(target) }}</span>
                <span class="wb-online-dot" :class="terminalDotClass(target)" aria-hidden="true"></span>
              </button>
            </div>
            <div v-if="terminalGuide === 'remote' || (selectedRemoteTarget && sectionView === 'splice')" class="wb-terminal-guide wb-remote-guide" role="status">
              <p class="wb-remote-guide-summary" :title="remoteGuideText">{{ remoteGuideText }}</p>
              <div v-if="selectedRemoteTarget" class="wb-terminal-detail">
                <div class="wb-terminal-detail-head">
                  <span class="wb-terminal-detail-cmd" :title="targetMetaLine(selectedRemoteTarget)">{{ targetMetaLine(selectedRemoteTarget) }}</span>
                  <span class="wb-remote-state-badge" :title="targetStateLabel(selectedRemoteTarget)">{{ targetStateLabel(selectedRemoteTarget) }}</span>
                </div>
                <p v-if="selectedRemoteTarget.unsupportedReason && selectedRemoteTarget.unsupportedReason !== remoteGuideText" class="wb-remote-diag-line" :title="selectedRemoteTarget.unsupportedReason">{{ selectedRemoteTarget.unsupportedReason }}</p>
                <div v-if="terminalStore.selectedTargetId === selectedRemoteTarget.targetId" class="wb-terminal-events">
                  <p v-if="terminalStore.eventsLoading">{{ t('checking') }}</p>
                  <p v-else-if="terminalStore.eventsError" class="wb-remote-diag-line" :title="terminalStore.eventsError">{{ terminalStore.eventsError }}</p>
                  <p v-else-if="terminalStore.eventsGap">{{ t('terminalHistoryGap') }}</p>
                  <p v-for="ev in terminalStore.targetEvents.slice(-5)" :key="`${ev.cursor}:${ev.sequence}`" class="wb-terminal-ev-line" :title="ev.text ? `${ev.type} · ${ev.text}` : ev.type"><span>{{ ev.type }}</span><span v-if="ev.text"> · {{ ev.text }}</span></p>
                </div>
              </div>
              <details v-if="remoteHasExtendedDiagnostic" class="wb-local-collapsible">
                <summary>
                  <span>{{ t('remoteFullDiagnostic') }}</span>
                  <span class="wb-local-diag-tag">{{ remoteStatusText }}</span>
                </summary>
                <div class="wb-local-collapsible-body">
                  <p>{{ remoteGuideText }}</p>
                  <p v-if="selectedRemoteTarget?.unsupportedReason && selectedRemoteTarget.unsupportedReason !== remoteGuideText">{{ selectedRemoteTarget.unsupportedReason }}</p>
                  <p v-if="terminalStore.eventsError">{{ terminalStore.eventsError }}</p>
                  <p v-else-if="terminalStore.error">{{ terminalStore.error }}</p>
                </div>
              </details>
            </div>
            </template>
          </article>

          <el-dialog v-model="remoteHostDialogOpen" append-to-body destroy-on-close width="min(480px, 94vw)" :title="t('pairRemoteHost')" class="wb-overlay" @closed="closeRemoteHostDialog">
            <div class="wb-remote-host-dialog">
              <p>{{ t('remotePairingBoundary') }}</p>
              <ul v-if="terminalStore.remoteHosts.length" class="wb-remote-host-list">
                <li v-for="host in terminalStore.remoteHosts" :key="host.hostId">
                  <span>{{ host.name }} · {{ host.connectionState }}</span>
                  <button v-if="host.registered && host.connectionState !== 'revoked'" type="button" :disabled="remoteHostBusy" @click="revokeRemoteHost(host)">{{ t('revokeRemoteHost') }}</button>
                </li>
              </ul>
              <p v-if="!availableRemoteHosts.length">{{ t('remoteHostsNone') }}</p>
              <form @submit.prevent="registerRemoteHost">
                <label>{{ t('remoteHostId') }}
                  <select v-model="remoteHostId" required>
                    <option value="" disabled>—</option>
                    <option v-for="host in availableRemoteHosts" :key="host.hostId" :value="host.hostId">{{ host.hostId }}</option>
                  </select>
                </label>
                <label>{{ t('remoteHostName') }}<input v-model="remoteHostName" maxlength="100" required></label>
                <label class="wb-remote-host-check"><input v-model="remoteHostConfirmed" type="checkbox" required> {{ t('confirmRemoteHostRegistration') }}</label>
                <button type="submit" :disabled="remoteHostBusy || !remoteHostConfirmed || !remoteHostId">{{ t('pairRemoteHost') }}</button>
              </form>
              <p v-if="remoteHostError" role="alert">{{ remoteHostError }}</p>
            </div>
          </el-dialog>

          <!-- Workspace Tab Context (Single unified source) -->
          <div v-if="sectionView === 'splice'" data-workspace-context class="wb-pulse-section">
            <div class="wb-module-head">
              <h2>{{ t('workspaceContext') }}</h2>
              <button type="button" class="wb-context-action-btn" :disabled="!agentStore.sessionId" @click="openAction('files')">{{ t('manageFiles') }}</button>
            </div>
            <div class="wb-context-list">
              <div class="wb-context-row"><span class="wb-context-name">{{ t('authorizedScope') }}</span><span class="wb-context-state">{{ scopeSummaryText }}</span></div>
              <div class="wb-context-row"><span class="wb-context-name">{{ workspaceKbLabel || $t('agent.knowledge.selectorNone') }}</span><span class="wb-context-state">{{ t('knowledge') }}</span></div>
              <div v-for="dir in observedLocalWorkspaces" :key="dir.cwd" class="wb-context-row" :title="dir.cwd">
                <span class="wb-context-name wb-mono-text">{{ dir.cwd }}</span>
                <span class="wb-context-state is-live">{{ t('observedWorkspaceTag', { n: dir.count }) }}</span>
              </div>
              <div v-for="file in loadedFiles.slice(0, 4)" :key="file.id" class="wb-context-row"><span class="wb-context-name wb-mono-text">{{ file.fileName }}</span><span class="wb-context-state">{{ t('loadedFile') }}</span></div>
            </div>
          </div>
        </section>
      </div>
      <!-- Bottom Compact Local Terminal Process Strip (Neutral Bars When Unmonitored) -->
      <div class="wb-monitor-strip-wrap">
        <div class="wb-monitor-strip">
          <div class="wb-monitor-label">
            <span class="wb-online-dot" :class="{ 'is-online': terminalStore.localMonitorActive }" aria-hidden="true"></span>
            <span>{{ t('localProcessStrip') }}</span>
          </div>
          <div class="wb-activity-bars" :data-has-process-samples="String(telemetry.hasProcessSamples)" :aria-label="telemetry.hasProcessSamples ? t('processActivity') : t('processUnmonitored')" :title="telemetry.hasProcessSamples ? t('processActivity') : t('processUnmonitored')">
            <span v-for="bar in telemetry.activityBars" :key="bar.index" class="wb-act-bar" :class="`is-${bar.tone}`" :style="{ height: `${bar.heightPct}%` }"></span>
          </div>
          <button type="button" class="wb-monitor-btn" :disabled="terminalStore.loading" @click="onCheckMonitor">{{ monitorButtonText }}</button>
        </div>
      </div>

      <!-- Bottom Scrollable Utility & Live Terminal CLI Dock -->
      <footer class="wb-sidebar-tools no-scrollbar" data-purpose="sidebar-footer" :aria-label="t('tools')">
        <div class="wb-dock-track">
          <button type="button" class="wb-foot-btn" :title="t('mcp')" :aria-label="t('mcp')" @click="openAction('mcp')">
            <svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.8" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true"><rect x="3" y="3" width="7" height="7" rx="1.5" /><rect x="14" y="3" width="7" height="7" rx="1.5" /><rect x="3" y="14" width="7" height="7" rx="1.5" /><rect x="14" y="14" width="7" height="7" rx="1.5" /></svg>
            <span v-if="enabledMcpCount" class="wb-foot-badge">{{ enabledMcpCount }}</span>
          </button>
          <button type="button" class="wb-foot-btn" :title="t('tune')" :aria-label="t('tune')" @click="openAction('tune')">
            <svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.8" stroke-linecap="round" aria-hidden="true"><path d="M4 6h16M4 12h16M4 18h16" /><circle cx="9" cy="6" r="2" fill="currentColor" /><circle cx="15" cy="12" r="2" fill="currentColor" /><circle cx="10" cy="18" r="2" fill="currentColor" /></svg>
          </button>
          <button type="button" class="wb-foot-btn" :title="t('providers')" :aria-label="t('providers')" @click="openAction('providers')">
            <svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.8" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true"><circle cx="12" cy="12" r="3" /><path d="M19.4 15a1.65 1.65 0 0 0 .33 1.82l.06.06a2 2 0 1 1-2.83 2.83l-.06-.06a1.65 1.65 0 0 0-1.82-.33 1.65 1.65 0 0 0-1 1.51V21a2 2 0 0 1-4 0v-.09A1.65 1.65 0 0 0 9 19.4a1.65 1.65 0 0 0-1.82.33l-.06.06a2 2 0 1 1-2.83-2.83l-.06-.06a1.65 1.65 0 0 0 .33-1.82 1.65 1.65 0 0 0-1.51-1H3a2 2 0 0 1 0-4h.09A1.65 1.65 0 0 0 4.6 9a1.65 1.65 0 0 0-.33-1.82l-.06-.06a2 2 0 1 1 2.83-2.83l.06.06a1.65 1.65 0 0 0 1.82.33H9a1.65 1.65 0 0 0 1-1.51V3a2 2 0 0 1 4 0v.09a1.65 1.65 0 0 0 1 1.51 1.65 1.65 0 0 0 1.82-.33l.06-.06a2 2 0 1 1 2.83 2.83l-.06.06a1.65 1.65 0 0 0-.33 1.82V9c.26.6.84 1 1.51 1H21a2 2 0 0 1 0 4h-.09c-.67 0-1.25.4-1.51 1z" /></svg>
          </button>
          <button type="button" class="wb-foot-btn is-knowledge" :title="t('knowledge')" :aria-label="t('knowledge')" @click="openAction('knowledge')">
            <svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.8" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true"><path d="M2 3h6a4 4 0 0 1 4 4v14a3 3 0 0 0-3-3H2z" /><path d="M22 3h-6a4 4 0 0 0-4 4v14a3 3 0 0 1 3-3h7z" /></svg>
          </button>
          <button type="button" class="wb-foot-btn is-amber" :disabled="!agentStore.sessionId" :title="t('memory')" :aria-label="t('memory')" @click="openAction('memory')">
            <svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" aria-hidden="true"><path d="M12 2v20M2 12h20M4.9 4.9l14.2 14.2M19.1 4.9 4.9 19.1" /></svg>
          </button>
          <button type="button" class="wb-foot-btn is-sky" :disabled="!agentStore.sessionId || !artifactCount" :title="`${t('artifacts')} (${artifactCount})`" :aria-label="t('artifacts')" @click="openAction('artifacts')">
            <svg viewBox="0 0 24 24" fill="currentColor" aria-hidden="true"><path d="M12 2L14.6 9.4L22 12L14.6 14.6L12 22L9.4 14.6L2 12L9.4 9.4L12 2Z" /></svg>
            <span v-if="artifactCount" class="wb-foot-badge">{{ artifactCount }}</span>
          </button>
          <button v-if="!terminalStore.groupedOnlineCli.length" type="button" class="wb-foot-btn is-indigo" :title="terminalDockTitle" :aria-label="terminalDockTitle" @click="onOpenTerminalDock">
            <svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true"><path d="m4 17 6-6-6-6M12 19h8" /></svg>
          </button>
          <button v-for="group in terminalStore.groupedLocalCli" :key="'native-' + group.kind" type="button" class="wb-foot-btn is-indigo"
            :title="localProductName(group.kind) + ' (' + group.targets.length + ')'" :aria-label="localProductName(group.kind) + ' (' + group.targets.length + ')'"
            @click="sectionView = 'splice'; terminalGuide = 'local'; selectedLocalProduct = group.kind; localTerminalExpanded = true">
            <span>{{ localProductName(group.kind) }}</span><span class="wb-foot-count">{{ group.targets.length }}</span>
          </button>
          <button v-for="group in terminalStore.groupedOnlineCli" :key="group.kind" type="button" class="wb-foot-btn is-indigo" :title="`${group.kind} (${group.targets.length})`" :aria-label="`${group.kind} (${group.targets.length})`" @click="onOpenTerminalDock">
            <svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true"><path d="m4 17 6-6-6-6M12 19h8" /></svg>
            <span v-if="group.targets.length > 1" class="wb-foot-badge">{{ group.targets.length }}</span>
          </button>
        </div>
      </footer>
    </template>
  </aside>
</template>

<script setup>
import { localSessionKey, localSessionResumeReason as resumeReasonForLocalSession } from './externalTerminalModel.mjs'
import { LEGACY_LOCAL_OBSERVATION_PRODUCT_IDS, LOCAL_OBSERVATION_PRODUCT_IDS, enabledLocalObservationProducts } from '@/services/terminalApi'
import { computed, inject, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import { useI18n } from 'vue-i18n'
import { ElMessage, ElMessageBox } from 'element-plus'
import ParticleSphereLoader from '@/components/common/ParticleSphereLoader.vue'
import dayjs from 'dayjs'
import { AI_ASSISTANT_CHAT_ID, useAgentStore } from '@/stores/agent'
import { useAgentProvidersStore } from '@/stores/agentProviders'
import { useChatStore } from '@/stores/chat'
import { useSettingsStore } from '@/stores/settings'
import { useKnowledgeStore } from '@/stores/knowledge'
import { useAgentWorkspaceStore } from '@/stores/agentWorkspace'
import { useUserStore } from '@/stores/user'
import { sameAccountSession } from '@/router/navigation'
import { buildRunView } from './runView.js'
import { HEATMAP_CAPACITY_FUSED, HEATMAP_CAPACITY_RUN, collectWorkbenchTelemetry } from './workbenchTelemetry.js'
import { useExternalTerminalStore } from '@/stores/externalTerminal'

const { t: globalT } = useI18n({ useScope: 'global' })
const { t } = useI18n({ messages: {
  en: {
    workbench: 'AI workbench',
    moduleFilter: 'Module filter',
    tab: { all: 'All', pulse: 'Runs', quire: 'Sessions', splice: 'Workspace' },
    modelUnknown: 'Model not reported',
    latestModelCallLatency: 'Latest model call: {ms} ms',
    lastCompletedCall: 'Last completed: {model} · {ms} ms',
    kbSources: '{n} KB source | {n} KB sources',
    agentSessions: 'Agent sessions',
    agentGroupNotice: 'AI assistant session hierarchy',
    defaultAgentRoot: 'AI Assistant · No active session',
    noActiveSessionHint: 'Click to create a new conversation',
    oneRunning: '1 running',
    collapseTree: 'Collapse session tree',
    expandTree: 'Expand session tree',
    workspaceAndTerminals: 'Workspace & External Terminals',
    onlineCount: 'Online {n}',
    targetCount: '{n}',
    workspace:'Session workspace',
    toggleWorkspace: 'Toggle session workspace details',
    workspaceSummary: '{files} files · {done}/{total} tasks',
    taskProgressAria: 'Task completion {pct}%',
    taskProgressEmpty: 'No tasks recorded',
    workspaceContext: 'Workspace context',
    manageFiles: 'Files',
    authorizedScope: 'Authorized scope',
    scopePrivateOnly: 'Private only',
    scopeTargetsCount: '{n} target(s)',
    loadedCount: '{n} loaded',
    unwiredShort: '—',
    notReported: 'Not reported',
    lastInput: 'Last input',
    partialSuffix: ' (partial)',
    priorReceiptIncomplete: 'Prior receipt {tokens} (incomplete)',
    heatmapAria: 'Model latency distribution: {count} of {capacity} samples',
    heatmapSummary: '{count}/{capacity} model samples · {min}–{max}ms',
    heatmapSingleSample: '1 model sample recorded; run more turns to build a distribution.',
    heatmapEmpty: 'No model latency samples yet. Send a turn to plot real response times.',
    runSteps: 'Execution steps',
    stepCount: '{n} steps',
    reusedTag: 'Reused',
    noTraceForRun: 'No step trace recorded for this run.',
    noStepsYet: 'No execution steps recorded in this session yet.',
    recentRuns: 'Recent runs',
    recordedRunsCount: '{n} runs recorded in session',
    noRunsRecorded: 'No runs recorded in the current session yet.',
    transportFailedNoRun: '{n} failed request(s) with no confirmed backend run; not counted among recorded runs.',
    legacySnapshotsNoTrace: '{n} legacy snapshot message(s) without trace are not fabricated as runs.',
    historyRunInspect: 'Selected run (read-only)',
    inspectingHistoryReadonly: 'Viewing historical run (read-only; live session unchanged)',
    backToLatestRun: 'Latest',
    localExternalTerminals: 'Local External Terminals',
    remoteTerminal: 'Remote Terminal',
    toggleLocalTerminals: 'Expand or collapse local terminal section',
    toggleRemoteTerminals: 'Expand or collapse remote terminal section',
    TERMINAL_TARGET_BINDING_REQUIRED: 'The terminal target has no verified instance, host epoch or generation. Refresh before opening details.',
    localProcessStrip: 'Local terminal processes',
    processActivity: 'Process activity',
    processUnmonitored: 'No local process samples (not monitored)',
    enableMonitor: 'Check status',
    monitorActive: 'Connected',
    checking: 'Checking…',
    localSessionObservation: 'Local session observation',
    localProductSelection: 'Local observation products',
    localProductClaude: 'Claude Code',
    localProductPi: 'Pi CLI',
    localProductCodex: 'Codex',
    localAuthSettings: 'Auth & scope',
    localSessionDetails: 'Details',
    localDiagnostics: 'Status & activation notes',
    showAllProducts: 'All',
    refreshRemote: 'Refresh remote terminals',
    remoteFullDiagnostic: 'Full diagnostic',
    codexDryRunEmpty: 'This Codex CLI version is unsupported for local session observation; no session is shown as live.',
    observedWorkspaceTag: '{n} live',
    openAuthSettings: 'Configure consent',
    localSetupState: 'Setup: {state}',
    localDiscoveryState: 'Discovery: {state}',
    localObservationErrors: '{count} observation record(s) rejected.',
    nativeHelperState: 'Native metadata helper: {state}',
    codexLocalDryRun: 'unsupported Codex CLI version',
    localWorkspaceBindingConsent: 'Also record reported cwd and Pi session-file path (no file contents)',
    localTerminalFocusConsent: 'Allow controlling TTY checks and macOS automation to focus one exact running Terminal.app tab (no commands or PTY attach)',
    updateLocalObservationScope: 'Update local observation scope',
    workspaceCliSessions: 'Observed CLI sessions',
    workspaceNotReported: 'Workspace not reported',
    allWorkspaces: 'All workspaces',
    noneReported: 'none reported',
    localSessionSourceEvent: '{source} · {event}',
    localSessionProcessIdentity: 'process {pid} · lifecycle generation {generation}',
    localSessionTimes: 'first observed {startedAt} · last observed {observedAt}',
    localSessionCapabilities: 'capabilities: {capabilities}',
    focusExistingTerminal: 'Focus running terminal',
    localFocusedTerminal: 'Focused the running Terminal.app session.',
    resumeToNewTerminal: 'Focus running terminal',
    restoreCopyToNewTerminal: 'Focus running terminal',
    LOCAL_SESSION_WORKSPACE_CONSENT_REQUIRED: 'Workspace binding consent is required before focusing this session.',
    LOCAL_SESSION_WORKSPACE_UNAVAILABLE: 'Workspace path was not reported or is unavailable.',
    LOCAL_SESSION_AUTHORIZATION_CHANGED: 'Authorization or epoch changed; refresh local observation.',
    LOCAL_SESSION_TERMINAL_UNSUPPORTED_PLATFORM: 'Exact terminal focus is unsupported on this platform.',
    LOCAL_SESSION_BRIDGE_REQUIRED: 'The native local-session bridge is unavailable.',
    LOCAL_SESSION_PRODUCT_UNSUPPORTED: 'The CLI product process could not be verified.',
    LOCAL_SESSION_NOT_RUNNING: 'The session is no longer live.',
    LOCAL_SESSION_IDENTITY_CHANGED: 'Session identity changed; refresh before focusing.',
    LOCAL_SESSION_FILE_UNAVAILABLE: 'The exact saved session path is missing, empty, or unavailable.',
    LOCAL_SESSION_IDENTITY_INVALID: 'The local session identity is incomplete or unsupported.',
    LOCAL_SESSION_TERMINAL_OPEN_FAILED: 'Could not focus the existing Terminal.app tab.',
    LOCAL_SESSION_TERMINAL_AUTOMATION_DENIED: 'macOS denied Terminal automation. Grant Nexus permission in Privacy & Security, then retry.',
    LOCAL_SESSION_TERMINAL_TAB_NOT_FOUND: 'No Terminal.app tab has the verified process TTY.',
    LOCAL_SESSION_TERMINAL_TAB_AMBIGUOUS: 'More than one Terminal.app tab has the verified process TTY; focus was refused.',
    LOCAL_SESSION_PROCESS_UNVERIFIED: 'The running CLI PID, product, start identity, owner, or controlling TTY could not be verified.',
    LOCAL_SESSION_TERMINAL_FOCUS_CONSENT_REQUIRED: 'TTY inspection and terminal automation consent are required before focusing this session.',
    LOCAL_SESSION_TERMINAL_UNSUPPORTED: 'The running CLI does not belong to a supported Terminal.app process chain.',
    LOCAL_SESSION_NATIVE_HELPER_UNAVAILABLE: 'The native metadata helper is unavailable; local observation requires installed macOS Command Line Tools.',
    LOCAL_SESSION_NATIVE_HELPER_CONFLICT: 'The Nexus metadata helper was modified; installation was refused.',
    LOCAL_SESSION_FOCUS_RESULT_UNKNOWN: 'Authorization, process identity or dispatch changed during focus. The OS action may already have occurred; it will not be retried.',
    codexAwaitingHooks: 'Observer installed; trusted lifecycle events and loaded version identity are not yet verified. Focus is unavailable.',
    LOCAL_SESSION_CODEX_VERSION_IDENTITY_UNVERIFIED: 'The running Codex image could not be matched to the verified CLI version. Exact focus is unavailable.',
    CODEX_HOOK_VERSION_IDENTITY_UNVERIFIED: 'Codex code-signing identity could not be verified; installation was refused.',
    LOCAL_BRIDGE_CALLER_CHANGED: 'The page or account changed; the open request is no longer current.',
    localNativeConsentReminder: 'Choose local products and explicitly authorize workspace paths and Terminal automation. This is not CLI product login or remote-host access.',
    localResumeBoundary: 'Focuses the unique existing Terminal.app tab by verified process TTY. It does not start or attach a CLI, send input, or read terminal contents. iTerm2, tmux, IDE and ambiguous/missing tabs are unsupported.',
    localOpenedTerminal: 'Focused the existing terminal.',
    localObserveOn: 'Local observation enabled',
    localLastAction: 'Last local action: {state}',
    localObserverActivation: 'Only real lifecycle events are observed. Claude/Codex need a SessionStart; Codex hooks must be trusted in /hooks. Pi needs /reload. No history or process arguments are scanned.',
    processOnline: 'Process online',
    processOffline: 'Process not running',
    checkLocalObservation: 'Check',
    enableLocalObservation: 'Enable observation',
    revokeLocalObservation: 'Revoke observation',
    noObservedSessions: 'No verified running local CLI sessions. Native consent and real lifecycle events are required.',
    observedSessionState: { live: 'Session open', ended: 'Ended', unmatched: 'Process unverified' },
    observedTaskState: { idle: 'Idle', running: 'Running', aborted: 'Aborted', ended: 'Ended', unknown: 'Unknown' },
    confirmRevokeLocalObservation: 'Revoke local observation for the selected products?',
    pairRemoteHost: 'Pair remote host',
    revokeRemoteHost: 'Revoke remote host',
    remoteHostId: 'Configured host ID',
    remoteHostName: 'Display name',
    confirmRemoteHostRegistration: 'I confirm this remote host is configured for my account.',
    remotePairingBoundary: 'Pairing only registers a host already configured for this account; it does not start a connector or create a terminal session.',
    remoteHostsNone: 'No unregistered remote host is available for pairing.',
    remoteHostRegistered: 'Host registration completed.',
    localObserverNotConnected: 'Local connector not connected',
    claudeUnsupported: 'Attach control unsupported',
    remoteDisconnected: 'Remote node not connected',
    terminalServiceDisabled: 'Terminal service disabled',
    terminalUnauthorized: 'Authorization required',
    terminalUnavailable: 'Status unavailable',
    connectedTargetsCount: '{n} connected',
    firstLocalAuthorizationRequired: 'First enable requires explicit native consent for this computer.',
    localObservationRevoked: 'Local observation revoked; no local sessions are shown.',
    localGuideDisabled: 'Backend terminal observation (nexus.terminal) is disabled. No local process scan is performed.',
    localGuideUnauthorized: 'Sign in or check terminal authorization before inspecting external targets.',
    localGuideUnsupported: 'Reported target does not expose a supported attach control surface (unsupported).',
    localGuideEmpty: 'No local external terminal targets reported by Java. Register a local host and start the bounded connector.',
    localGuideReady: 'Showing real Java-reported local targets. Select a target to read bounded events.',
    remoteGuideDisabled: 'Backend terminal service is disabled. Enable nexus.terminal and register a remote host before connecting.',
    remoteGuideUnauthorized: 'Sign in or check terminal authorization before inspecting remote targets.',
    remoteGuideUnsupported: 'Selected remote target does not expose a supported attach control surface (unsupported).',
    remoteGuideEmpty: 'No remote terminal host is connected. Register a remote host via /api/terminal/hosts and start the bounded connector.',
    remoteGuideReady: 'Showing real Java-reported remote targets. Select a target to read bounded events.',
    terminalHistoryGap: 'Some earlier events were dropped by the bounded buffer (history gap).',
    tasks:'Tasks',
    files:'Files',
    loadedSearch:'Search loaded sessions, messages, tasks and files',
    listView:'List view',
    gridView:'Grid view',
    filter:'Task status',
    taskState:{all:'All',pending:'Pending',done:'Done',unknown:'Not reported'},
    noTasks:'No loaded tasks match this view.',
    noFiles:'No loaded files match this search.',
    loadedFile:'Loaded session file',
    telemetry:'Current run',
    tools:'Workbench tools and terminal CLI dock',
    mcp:'MCP services',
    tune:'Tune request',
    providers:'Model settings',
    knowledge:'Knowledge bases',
    memory:'Session memory',
    artifacts:'Artifacts',
    terminalDock: 'External terminal CLI status',
    actionUnavailable:'This entry is not available in the current view.',
    state: { unknown: 'Not reported', waiting_tool: 'Waiting for tool', waiting_approval: 'Waiting for approval', stop_requested: 'Stop unconfirmed', partial: 'Partially completed', idle: 'Idle', queued: 'Queued', running: 'Running', done: 'Completed', interrupted: 'Interrupted', cancelled: 'Cancelled', error: 'Failed', limited: 'Limit reached', skipped: 'Skipped' },
    phase: { context: 'Context', knowledge: 'Knowledge', web_search: 'Web search', attachments: 'Attachments', model: 'Model call', tool: 'Tool call', tools: 'Tools', collaboration: 'Collaboration', validate_output: 'Output validation', mock: 'Mock' },
    sessionActions: 'Session actions',
    creatingSession: 'Creating session…',
    activeTask: 'Active task',
    recent: 'Recent sessions',
    currentKnowledgeSelection: 'Current knowledge base selection: {name}',
    scopeUnavailable: 'Scope unavailable; no scope details are shown',
    deletePending: 'Deletion pending — retry delete',
    modelLatency: 'Model: {ms} ms',
    agentGroup: 'Agents',
    workspaceSection: 'Workspace & Runs',
    filesCount: '{n} files',
    sessions:'Sessions',
    views:'Sidebar views',
    view:{all:'All',tasks:'Tasks',sessions:'Sessions'},
    loadedOnly:'Loaded only',
    noPreview:'No message preview',
    terminal:'Terminals',
    unwired:'Not connected',
    terminalBoundary:'Terminal & repository not connected',
    githubUnwired:'GitHub is not connected.',
    sessionsBoundary:'Main sessions contain their owned sub-sessions.',
    spacesBoundary:'Spaces and additional agent presets are not connected.',
    scope:'Reading scope',
    existingConnectorTargets: 'Existing connector targets'
  },
  zh: {
    workbench: 'AI 工作台',
    moduleFilter: '模块筛选',
    tab: { all: '全部', pulse: '运行', quire: '会话', splice: '工作区' },
    modelUnknown: '模型未报告',
    latestModelCallLatency: '最近模型调用 {ms} 毫秒',
    lastCompletedCall: '最近完成：{model} · {ms}ms',
    kbSources: '{n} 个知识库来源',
    agentSessions: '智能体会话',
    agentGroupNotice: '智能体会话层级树',
    defaultAgentRoot: 'AI 助手 · 暂无当前会话',
    noActiveSessionHint: '点击新建会话',
    oneRunning: '1 运行中',
    collapseTree: '折叠会话树',
    expandTree: '展开会话树',
    workspaceAndTerminals: '工作区与外部终端',
    onlineCount: '在线 {n}',
    targetCount: '{n} 个',
    workspace:'会话工作区',
    toggleWorkspace: '展开或收起会话工作区明细',
    workspaceSummary: '{files} 文件 · {done}/{total} 任务',
    taskProgressAria: '任务完成进度 {pct}%',
    taskProgressEmpty: '暂无任务进度',
    workspaceContext: '工作区与授权上下文',
    manageFiles: '管理文件',
    authorizedScope: '读取授权范围',
    scopePrivateOnly: '仅私有对话',
    scopeTargetsCount: '{n} 个已授权目标',
    loadedCount: '{n} 项已加载',
    unwiredShort: '—',
    notReported: '未上报',
    lastInput: '本轮输入',
    partialSuffix: '（部分）',
    priorReceiptIncomplete: '截至旧回执 {tokens}（未完成）',
    heatmapAria: '模型响应耗时分布：已采集 {count}/{capacity} 次样本',
    heatmapSummary: '已采集 {count}/{capacity} 次模型调用 · {min}–{max}ms',
    heatmapSingleSample: '已采集 1 条真实耗时样本，更多调用后形成分布。',
    heatmapEmpty: '暂无真实模型耗时样本，发起对话后按实际耗时渲染分布。',
    runSteps: '本轮执行步骤',
    stepCount: '{n} 步',
    reusedTag: '复用',
    noTraceForRun: '该轮记录未提供步骤 trace，不虚构执行步骤。',
    noStepsYet: '当前会话尚无已上报的执行步骤。',
    recentRuns: '近期运行记录',
    recordedRunsCount: '本会话已记录 {n} 轮',
    noRunsRecorded: '当前会话尚无已记录的真实运行轮次。',
    transportFailedNoRun: '存在 {n} 次请求传输失败且未确认后台运行（未计入已记录运行轮次）。',
    legacySnapshotsNoTrace: '已有 {n} 条无 trace 旧快照记录（未提供运行轨迹，不造 run）。',
    historyRunInspect: '历史运行（只读）',
    inspectingHistoryReadonly: '只读查看历史运行，不影响当前会话与输入',
    backToLatestRun: '返回最新',
    localExternalTerminals: '本机外部终端',
    remoteTerminal: '远程终端',
    toggleLocalTerminals: '展开或收起本机终端区域',
    toggleRemoteTerminals: '展开或收起远程终端区域',
    TERMINAL_TARGET_BINDING_REQUIRED: '终端条目缺少有效实例、主机 epoch 或 generation，请刷新后再打开详情。',
    localProcessStrip: '本机终端进程',
    processActivity: '进程活跃度',
    processUnmonitored: '未监控（无真实进程采样）',
    enableMonitor: '启用监控',
    monitorActive: '已连接',
    checking: '检查中…',
    localSessionObservation: '本机会话观察',
    localProductSelection: '本机观察产品',
    localProductClaude: 'Claude Code',
    localProductPi: 'Pi CLI',
    localProductCodex: 'Codex',
    localAuthSettings: '授权与范围',
    localSessionDetails: '会话明细',
    localDiagnostics: '状态与生效说明',
    showAllProducts: '全部',
    refreshRemote: '刷新远程终端',
    remoteFullDiagnostic: '完整说明与诊断',
    codexDryRunEmpty: '此 Codex CLI 版本不受本机会话观察支持；不会把会话显示为运行中。',
    observedWorkspaceTag: '{n} 运行中',
    openAuthSettings: '去开启工作区授权',
    localSetupState: '设置：{state}',
    localDiscoveryState: '发现状态：{state}',
    localObservationErrors: '已拒收 {count} 条观察记录。',
    nativeHelperState: '本机 metadata helper：{state}',
    codexLocalDryRun: 'Codex CLI 版本不受支持',
    localWorkspaceBindingConsent: '同时记录上报的 cwd 和 Pi session 文件路径（不读取正文）',
    localTerminalFocusConsent: '允许检查 controlling TTY，并通过 macOS 自动化聚焦唯一匹配的现有 Terminal.app 标签页（不输入命令、不附着 PTY）',
    updateLocalObservationScope: '更新本机观察范围',
    workspaceCliSessions: '已发现的 CLI 会话',
    workspaceNotReported: '未上报工作区',
    allWorkspaces: '全部工作区',
    noneReported: '未上报',
    localSessionSourceEvent: '{source} · {event}',
    localSessionProcessIdentity: '进程 {pid} · 生命周期代次 {generation}',
    localSessionTimes: '首次观察 {startedAt} · 最近观察 {observedAt}',
    localSessionCapabilities: '能力：{capabilities}',
    focusExistingTerminal: '聚焦正在运行的终端',
    localFocusedTerminal: '已聚焦正在运行的 Terminal.app 会话。',
    resumeToNewTerminal: '聚焦正在运行的终端',
    restoreCopyToNewTerminal: '聚焦正在运行的终端',
    LOCAL_SESSION_WORKSPACE_CONSENT_REQUIRED: '聚焦此会话前必须先授予工作区绑定授权。',
    LOCAL_SESSION_WORKSPACE_UNAVAILABLE: '未上报工作区路径或路径不可用。',
    LOCAL_SESSION_AUTHORIZATION_CHANGED: '本机授权或 epoch 已变化，请刷新本机观察。',
    LOCAL_SESSION_TERMINAL_UNSUPPORTED_PLATFORM: '当前平台不支持精确聚焦本机终端。',
    LOCAL_SESSION_BRIDGE_REQUIRED: '本机会话安全桥不可用。',
    LOCAL_SESSION_PRODUCT_UNSUPPORTED: '当前产品没有已核验的本机观察路径。',
    LOCAL_SESSION_NOT_RUNNING: '会话已不再运行。',
    LOCAL_SESSION_IDENTITY_CHANGED: '会话身份已变化，请刷新后再聚焦。',
    LOCAL_SESSION_FILE_UNAVAILABLE: '准确的已保存会话文件未上报、为空或不可用。',
    LOCAL_SESSION_IDENTITY_INVALID: '本机会话身份不完整或当前不支持。',
    LOCAL_SESSION_TERMINAL_OPEN_FAILED: '无法聚焦现有 Terminal.app 标签页。',
    LOCAL_SESSION_TERMINAL_AUTOMATION_DENIED: 'macOS 拒绝了 Terminal 自动化。请在“隐私与安全性”中允许 Nexus 后重试。',
    LOCAL_SESSION_TERMINAL_TAB_NOT_FOUND: '没有 Terminal.app 标签页对应此进程已验证的 TTY。',
    LOCAL_SESSION_TERMINAL_TAB_AMBIGUOUS: '多个 Terminal.app 标签页对应同一 TTY，已拒绝聚焦。',
    LOCAL_SESSION_PROCESS_UNVERIFIED: '无法验证运行中 CLI 的 PID、产品、启动身份、用户或 controlling TTY。',
    LOCAL_SESSION_TERMINAL_FOCUS_CONSENT_REQUIRED: '聚焦会话前必须明确授权 TTY 检查和终端自动化。',
    LOCAL_SESSION_TERMINAL_UNSUPPORTED: '该运行中 CLI 不属于受支持的 Terminal.app 进程祖先链。',
    LOCAL_SESSION_NATIVE_HELPER_UNAVAILABLE: '本机 metadata helper 不可用；本机观察需要已经安装 macOS Command Line Tools。',
    LOCAL_SESSION_NATIVE_HELPER_CONFLICT: 'Nexus metadata helper 已被修改，已拒绝安装。',
    LOCAL_SESSION_FOCUS_RESULT_UNKNOWN: '聚焦期间授权、进程身份或派发已变化。OS 动作可能已经发生，不会自动重试。',
    codexAwaitingHooks: '观察器已安装；已信任的生命周期事件和已加载版本身份尚未核验，暂不可聚焦。',
    LOCAL_SESSION_CODEX_VERSION_IDENTITY_UNVERIFIED: '正在运行的 Codex 加载镜像未能匹配已核 CLI 版本，暂不可精确聚焦。',
    CODEX_HOOK_VERSION_IDENTITY_UNVERIFIED: 'Codex 代码签名身份未能核验，已拒绝安装。',
    LOCAL_BRIDGE_CALLER_CHANGED: '页面或账号已变化，打开请求已失效。',
    localNativeConsentReminder: '请在本机明确选择产品，并分别授权工作区路径与终端自动化；这不等于 CLI 产品登录，也不授予远程主机权限。',
    localResumeBoundary: '按已验证的进程 TTY 聚焦唯一匹配的现有 Terminal.app 标签页。不启动或附着 CLI、不输入命令、不读取终端内容。iTerm2、tmux、IDE、缺失或重复标签页均不支持。',
    localOpenedTerminal: '已聚焦现有终端。',
    localObserveOn: '本机观察已启用',
    localLastAction: '最近本机操作：{state}',
    localObserverActivation: '仅观察真实生命周期事件；Claude/Codex 需产生新的 SessionStart，Codex hook 需在 /hooks 中信任，Pi 需 /reload。不倒读历史、不扫描进程参数。',
    processOnline: '进程在线',
    processOffline: '进程未运行',
    checkLocalObservation: '检查',
    enableLocalObservation: '启用观察',
    revokeLocalObservation: '撤销观察',
    noObservedSessions: '暂无已核验的本机运行中 CLI 会话；需本机授权及真实生命周期事件，不把进程当会话。',
    observedSessionState: { live: '会话未结束', ended: '已结束', unmatched: '进程未确认' },
    observedTaskState: { idle: '空闲', running: '运行中', aborted: '已中止', ended: '已结束', unknown: '未知' },
    confirmRevokeLocalObservation: '撤销所选产品的本机观察？',
    pairRemoteHost: '配对远程主机',
    revokeRemoteHost: '撤销远程主机',
    remoteHostId: '已配置主机 ID',
    remoteHostName: '显示名称',
    confirmRemoteHostRegistration: '我确认该远程主机已为当前账号配置。',
    remotePairingBoundary: '配对仅登记已为当前账号配置的主机；不会启动连接器或创建终端会话。',
    remoteHostsNone: '没有可配对的未登记远程主机。',
    remoteHostRegistered: '主机登记已完成。',
    localObserverNotConnected: '本机观察组件未连接',
    claudeUnsupported: '不支持 attach 控制面',
    remoteDisconnected: '远程节点未连接',
    terminalServiceDisabled: '终端服务未启用',
    terminalUnauthorized: '鉴权失败或未登录',
    terminalUnavailable: '状态读取失败',
    connectedTargetsCount: '已连接 {n} 项',
    firstLocalAuthorizationRequired: '首次开启前必须明确授予“这台电脑”的本机授权。',
    localObservationRevoked: '本机观察已撤销，不显示本机会话。',
    localGuideDisabled: '后端终端观测（nexus.terminal）未启用；前端不越权扫描本机进程。',
    localGuideUnauthorized: '终端接口授权失败或未登录，无法读取本机外部终端。',
    localGuideUnsupported: '该目标不支持 attach 控制面，后端真实状态为 unsupported。',
    localGuideEmpty: '暂未检测到 Java 上报的本机外部终端。请登记本机主机并启动受限连接器。',
    localGuideReady: '以下为 Java 真实上报的本机终端目标（按 location=local），横向切换只读查看有界事件。',
    remoteGuideDisabled: '后端终端服务未启用。请在配置启用 nexus.terminal 并登记远程主机后再连接。',
    remoteGuideUnauthorized: '终端接口授权失败或未登录，无法读取远程终端。',
    remoteGuideUnsupported: '当前选中的远程目标不支持 attach 控制面，后端真实状态为 unsupported。',
    remoteGuideEmpty: '远程节点未连接。请先通过 /api/terminal/hosts 登记远程主机并启动受限连接器，开关不会假成功。',
    remoteGuideReady: '以下为 Java 真实上报的远程终端目标（按 location=remote），横向切换只读查看有界事件。',
    terminalHistoryGap: '部分更早事件已超出有界缓冲区（history gap）。',
    tasks:'任务',
    files:'文件',
    loadedSearch:'搜索已加载的会话、消息、任务与文件',
    listView:'列表视图',
    gridView:'网格视图',
    filter:'任务状态',
    taskState:{all:'全部',pending:'待完成',done:'已完成',unknown:'状态未上报'},
    noTasks:'当前筛选没有已加载任务。',
    noFiles:'当前搜索没有已加载文件。',
    loadedFile:'已加载会话文件',
    telemetry:'本轮运行',
    tools:'底部快捷与外部终端 CLI',
    mcp:'MCP 服务',
    tune:'参数调优',
    providers:'模型设置',
    knowledge:'知识库管理',
    memory:'会话记忆',
    artifacts:'产物',
    terminalDock: '外部终端 CLI 状态',
    actionUnavailable:'当前视图无法打开此入口。',
    state: { unknown: '未上报', waiting_tool: '等待工具', waiting_approval: '等待审批', stop_requested: '停止待确认', partial: '部分完成', idle: '空闲', queued: '排队中', running: '运行中', done: '已完成', interrupted: '已中断', cancelled: '已取消', error: '失败', limited: '已达上限', skipped: '已跳过' },
    phase: { context: '上下文', knowledge: '知识库检索', web_search: '联网检索', attachments: '附件处理', model: '模型调用', tool: '工具调用', tools: '工具编排', collaboration: '多智能体协作', validate_output: '输出校验', mock: '模拟阶段' },
    sessionActions: '会话操作',
    creatingSession: '创建中…',
    activeTask: '当前任务',
    recent: '最近会话',
    currentKnowledgeSelection: '当前知识库选择：{name}',
    scopeUnavailable: '读取范围不可用；不会展示范围详情',
    deletePending: '删除尚未完成，可重试删除',
    modelLatency: '模型耗时 {ms} 毫秒',
    agentGroup: '智能体',
    workspaceSection: '工作区与运行',
    filesCount: '{n} 个文件',
    sessions:'会话',
    views:'侧栏视图',
    view:{all:'全部',tasks:'任务',sessions:'会话'},
    loadedOnly:'仅已加载',
    noPreview:'暂无消息摘要',
    terminal:'终端',
    unwired:'未接入',
    terminalBoundary:'终端与仓库尚未接入',
    githubUnwired:'GitHub 尚未接入。',
    sessionsBoundary:'主会话下显示真实分会话。',
    spacesBoundary:'空间与其它智能体预设未接入。',
    scope:'读取范围',
    existingConnectorTargets: '已登记的连接器目标'
  }
} })
const agentStore = useAgentStore()
const externalTerminal = useExternalTerminalStore()
const terminalStore = externalTerminal
const stopTerminalObserving = terminalStore.observe()
const settings = useSettingsStore()
const providersStore = useAgentProvidersStore()
const chatStore = useChatStore()
const knowledgeStore = useKnowledgeStore()
const workspace = useAgentWorkspaceStore(), user = useUserStore()
const selectedLocalObservationProducts = ref([...LEGACY_LOCAL_OBSERVATION_PRODUCT_IDS])
const localWorkspaceBinding = ref(false)
const localTerminalFocus = ref(false)
const selectedLocalProduct = ref('all')
const selectedWorkspace = ref('')
const localConfigOpen = ref(null)
const localProductStripRef = ref(null)
const remoteTerminalStripRef = ref(null), terminalStripDragging = ref(null)
let terminalStripDrag = null, terminalStripClick = null
const localObservationProducts = [
  { id: 'claude-code', label: 'localProductClaude' },
  { id: 'pi-cli', label: 'localProductPi' },
  { id: 'codex', label: 'localProductCodex' }
]
const enabledLocalProducts = computed(() => enabledLocalObservationProducts(terminalStore.localSetup, user.currentUser?.id))
const localAuthExpanded = computed(() => localConfigOpen.value ?? !enabledLocalProducts.value.length)
const visibleLocalSessions = computed(() => terminalStore.liveLocalSessions.filter(session =>
  (selectedLocalProduct.value === 'all' || session.agentKind === selectedLocalProduct.value) &&
  (!selectedWorkspace.value || session.cwd === selectedWorkspace.value)))
watch([selectedLocalProduct, selectedWorkspace], () => terminalStore.cancelLocalSessionOpen(), { flush: 'sync' })
const observedLocalWorkspaces = computed(() => {
  const counts = new Map()
  for (const session of terminalStore.liveLocalSessions) {
    if (!session.cwd) continue
    counts.set(session.cwd, (counts.get(session.cwd) || 0) + 1)
  }
  return [...counts.entries()].map(([cwd, count]) => ({ cwd, count }))
})
const selectedLocalDetailLeft = computed(() => selectedLocalProduct.value === 'all'
  ? t('localDiscoveryState', { state: terminalStore.localDiscovery.status })
  : selectedLocalProduct.value)
const localObservationSummary = computed(() => {
  if (terminalStore.localLiveSessionCount) return t('onlineCount', { n: terminalStore.localLiveSessionCount })
  if (terminalStore.localSetup.status === 'authorization_required') return t('firstLocalAuthorizationRequired')
  if (terminalStore.localSetup.status === 'revoked') return t('localObservationRevoked')
  if (enabledLocalProducts.value.length) return t('noObservedSessions')
  return t('localSetupState', { state: terminalStore.localSetup.status })
})
const selectedLocalDetailRight = computed(() => selectedLocalProduct.value === 'all'
  ? localObservationSummary.value
  : localProductStatus(selectedLocalProduct.value))
function selectLocalProduct(kind) {
  selectedLocalProduct.value = selectedLocalProduct.value === kind ? 'all' : kind
}
function startTerminalStripDrag(event, kind) {
  if (event.pointerType !== 'mouse' || event.button !== 0) return
  terminalStripClick = null
  const el = event.currentTarget
  if (el.scrollWidth <= el.clientWidth) return
  const capture = event.target.closest('button') || el
  terminalStripDrag = { el, capture, kind, pointerId: event.pointerId, x: event.clientX, y: event.clientY, left: el.scrollLeft, moved: false }
  capture.setPointerCapture(event.pointerId)
}
function moveTerminalStripDrag(event) {
  const drag = terminalStripDrag
  if (!drag || event.pointerId !== drag.pointerId) return
  const delta = event.clientX - drag.x
  if (!drag.moved && (Math.abs(delta) < 5 || Math.abs(delta) < Math.abs(event.clientY - drag.y))) return
  drag.moved = true; terminalStripDragging.value = drag.kind
  event.preventDefault()
  drag.el.scrollLeft = drag.left - delta
}
function endTerminalStripDrag(event) {
  const drag = terminalStripDrag
  if (!drag || event.pointerId !== drag.pointerId) return
  terminalStripClick = drag.moved ? drag.el : null
  terminalStripDrag = null; terminalStripDragging.value = null
  if (drag.capture.hasPointerCapture(drag.pointerId)) drag.capture.releasePointerCapture(drag.pointerId)
}
function cancelTerminalStripDrag() {
  const drag = terminalStripDrag
  if (!drag) return
  terminalStripClick = drag.moved ? drag.el : null
  terminalStripDrag = null; terminalStripDragging.value = null
  if (drag.capture.hasPointerCapture(drag.pointerId)) drag.capture.releasePointerCapture(drag.pointerId)
}
function onTerminalStripBlur(event) {
  if (!event.currentTarget.contains(event.relatedTarget)) cancelTerminalStripDrag()
}
function onTerminalStripClick(event) {
  if (event.detail === 0 || terminalStripClick !== event.currentTarget) return
  terminalStripClick = null
  event.preventDefault(); event.stopPropagation()
}
watch([localProductStripRef, remoteTerminalStripRef], cancelTerminalStripDrag, { flush: 'sync' })
function localProductSessionCount(kind) {
  return terminalStore.liveLocalSessions.filter(session => session.agentKind === kind).length
}
function localProductDotClass(kind) {
  if (terminalStore.localSetup.products?.[kind]?.status === 'unsupported') return 'is-unsupported'
  if (terminalStore.localSetup.installErrors?.[kind]) return 'is-warn'
  if (localProductSessionCount(kind) > 0) return 'is-online'
  return enabledLocalProducts.value.includes(kind) ? 'is-armed' : ''
}
const canEnableLocalObservation = computed(() => selectedLocalObservationProducts.value.some(kind =>
  LOCAL_OBSERVATION_PRODUCT_IDS.includes(kind) && terminalStore.localSetup.products?.[kind]?.available === true &&
  (!enabledLocalProducts.value.includes(kind) || terminalStore.localSetup.products[kind].workspaceBinding !== localWorkspaceBinding.value ||
    terminalStore.localSetup.products[kind].terminalFocus !== localTerminalFocus.value)))
const canRevokeLocalObservation = computed(() => enabledLocalProducts.value.length > 0)
watch(() => enabledLocalProducts.value.map(kind => [terminalStore.localSetup.products?.[kind]?.workspaceBinding,
  terminalStore.localSetup.products?.[kind]?.terminalFocus]), scopes => {
  if (scopes.length && scopes.every(scope => scope[0] === true)) localWorkspaceBinding.value = true
  else if (scopes.length && scopes.every(scope => scope[0] === false)) localWorkspaceBinding.value = false
  if (scopes.length && scopes.every(scope => scope[1] === true)) localTerminalFocus.value = true
  else if (scopes.length && scopes.every(scope => scope[1] === false)) localTerminalFocus.value = false
}, { immediate: true })
const remoteHostDialogOpen = ref(false), remoteHostBusy = ref(false), remoteHostError = ref('')
const remoteHostId = ref(''), remoteHostName = ref(''), remoteHostConfirmed = ref(false), remoteHostAccount = ref(null)
const remoteHostSequence = ref(0)
const availableRemoteHosts = computed(() => terminalStore.remoteHosts.filter(host => !host.registered))
function remoteHostAccountCurrent(ticket) {
  if (!ticket) return false
  const current = user.captureSession()
  return Boolean(current.token) && ticket.owner === current.owner && ticket.token === current.token &&
    ticket.revision === current.revision && ticket.storedToken === current.storedToken && ticket.storedUser === current.storedUser
}
function currentRemoteHostDialog(sequence = remoteHostSequence.value) {
  return listAlive && sequence === remoteHostSequence.value && remoteHostDialogOpen.value && remoteHostAccountCurrent(remoteHostAccount.value)
}
async function openRemoteHostDialog() {
  if (!user.isLoggedIn) return false
  const sequence = ++remoteHostSequence.value
  remoteHostAccount.value = user.captureSession(); remoteHostDialogOpen.value = true; remoteHostBusy.value = false; remoteHostError.value = ''
  remoteHostId.value = ''; remoteHostName.value = ''; remoteHostConfirmed.value = false
  try { await terminalStore.refreshHosts() }
  catch (error) { if (currentRemoteHostDialog(sequence)) remoteHostError.value = error?.message || t('terminalUnavailable') }
  return currentRemoteHostDialog(sequence)
}
function closeRemoteHostDialog() {
  ++remoteHostSequence.value; remoteHostDialogOpen.value = false; remoteHostAccount.value = null
  remoteHostBusy.value = false; remoteHostConfirmed.value = false
}
async function registerRemoteHost() {
  const sequence = remoteHostSequence.value
  if (!currentRemoteHostDialog(sequence) || !remoteHostConfirmed.value || !remoteHostId.value || remoteHostBusy.value) return false
  remoteHostBusy.value = true; remoteHostError.value = ''
  try {
    await terminalStore.registerHost({ hostId: remoteHostId.value, name: remoteHostName.value.trim(), location: 'remote', confirmed: true })
    if (!currentRemoteHostDialog(sequence)) return false
    remoteHostConfirmed.value = false; remoteHostId.value = ''; remoteHostName.value = ''
    ElMessage.success(t('remoteHostRegistered'))
    await terminalStore.refreshList()
    return currentRemoteHostDialog(sequence)
  } catch (error) {
    if (currentRemoteHostDialog(sequence)) remoteHostError.value = error?.response?.data?.message || error?.message || t('terminalUnavailable')
    return false
  } finally { if (currentRemoteHostDialog(sequence)) remoteHostBusy.value = false }
}
async function revokeRemoteHost(host) {
  const sequence = remoteHostSequence.value
  if (!currentRemoteHostDialog(sequence) || !host?.hostId || !host.registered || remoteHostBusy.value) return false
  try {
    await ElMessageBox.confirm(`${t('revokeRemoteHost')}: ${host.name} (${host.hostId})`, t('pairRemoteHost'), {
      confirmButtonText: globalT('common.confirm'), cancelButtonText: globalT('common.cancel'), type: 'warning'
    })
  } catch { return false }
  if (!currentRemoteHostDialog(sequence)) return false
  remoteHostBusy.value = true
  try {
    await terminalStore.revokeHost(host.hostId)
    return currentRemoteHostDialog(sequence)
  } catch (error) {
    if (currentRemoteHostDialog(sequence)) remoteHostError.value = error?.message || t('terminalUnavailable')
    return false
  } finally { if (currentRemoteHostDialog(sequence)) remoteHostBusy.value = false }
}
watch(() => [user.currentUser?.id, user.token, user.captureSession().revision], () => {
  ++remoteHostSequence.value; remoteHostDialogOpen.value = false; remoteHostAccount.value = null
  remoteHostBusy.value = false; remoteHostError.value = ''; remoteHostConfirmed.value = false
  localWorkspaceBinding.value = false
  localTerminalFocus.value = false
  selectedLocalProduct.value = 'all'; localConfigOpen.value = null
  selectedWorkspace.value = ''
}, { flush: 'sync' })

async function checkLocalObservation() {
  await terminalStore.refreshLocalSetup()
  if (enabledLocalObservationProducts(terminalStore.localSetup, user.currentUser?.id).length) await terminalStore.refreshLocalProcesses()
}
async function enableLocalObservation() {
  if (!canEnableLocalObservation.value || terminalStore.localSetupBusy) return false
  const ticket = actionTicket(), box = {}
  if (!actionCurrent(ticket) || ownedConfirmation) return false
  ownedConfirmation = box
  try {
    await ElMessageBox.confirm(t('localNativeConsentReminder'), t('localSessionObservation'), {
      confirmButtonText: globalT('common.confirm'), cancelButtonText: globalT('common.cancel'), type: 'info'
    })
    if (!actionCurrent(ticket)) return false
    return await terminalStore.setupLocalObservation([...selectedLocalObservationProducts.value], {
      workspaceBinding: localWorkspaceBinding.value, terminalFocus: localTerminalFocus.value
    })
  } catch { return false }
  finally { if (ownedConfirmation === box) ownedConfirmation = null }
}
async function confirmRevokeLocalObservation(requestedProducts = selectedLocalObservationProducts.value) {
  const products = (Array.isArray(requestedProducts) ? requestedProducts : selectedLocalObservationProducts.value)
    .filter(kind => enabledLocalProducts.value.includes(kind))
  const ticket = actionTicket(), box = {}
  if (!products.length || terminalStore.localSetupBusy || !actionCurrent(ticket) || ownedConfirmation) return false
  ownedConfirmation = box
  try {
    await ElMessageBox.confirm(t('confirmRevokeLocalObservation'), t('localSessionObservation'), {
      confirmButtonText: globalT('common.confirm'), cancelButtonText: globalT('common.cancel'), type: 'warning'
    })
    if (!actionCurrent(ticket)) return false
    terminalStore.cancelLocalSessionOpen()
    return await terminalStore.revokeLocalObservation(products)
  } catch { return false }
  finally { if (ownedConfirmation === box) ownedConfirmation = null }
}
function toggleLocalObservationProduct(kind, checked) {
  if (!LOCAL_OBSERVATION_PRODUCT_IDS.includes(kind)) return
  selectedLocalObservationProducts.value = checked
    ? [...new Set([...selectedLocalObservationProducts.value, kind])]
    : selectedLocalObservationProducts.value.filter(product => product !== kind)
}
function localProductStatus(kind) {
  if (kind === 'codex' && terminalStore.localSetup.products?.codex?.status === 'version_identity_unverified') return t('LOCAL_SESSION_CODEX_VERSION_IDENTITY_UNVERIFIED')
  if (terminalStore.localSetup.products?.[kind]?.status === 'unsupported') return t('codexLocalDryRun')
  if (kind === 'codex' && enabledLocalProducts.value.includes(kind) && localProductSessionCount(kind) === 0) return t('codexAwaitingHooks')
  if (enabledLocalProducts.value.includes(kind)) return t('localObserveOn')
  const product = terminalStore.localSetup.products?.[kind]
  return terminalStore.localSetup.installErrors?.[kind] ? t(terminalStore.localSetup.installErrors[kind]) : product?.status || terminalStore.localSetup.status
}
function localSessionOpenLabel() { return t('focusExistingTerminal') }
function localSessionResumeReason(session) {
  return resumeReasonForLocalSession(session, { setup: terminalStore.localSetup, accountId: user.currentUser?.id,
    discoveryEpoch: terminalStore.localDiscovery.authorizationEpoch, platform: globalThis.electronAPI?.platform,
    bridgeAvailable: typeof globalThis.electronAPI?.openLocalAgentSession === 'function' })
}
async function openLocalSession(session) {
  const ticket = actionTicket()
  if (!actionCurrent(ticket) || localSessionResumeReason(session)) return false
  try {
    const result = await terminalStore.openLocalSession(session)
    if (actionCurrent(ticket) && result?.status === 'focused_existing_terminal') ElMessage.success(t('localFocusedTerminal'))
    return Boolean(result)
  } catch (error) {
    if (actionCurrent(ticket)) ElMessage.error(t(error?.code || error?.message || 'LOCAL_SESSION_IDENTITY_CHANGED'))
    return false
  }
}
function localProductName(kind) {
  const label = localObservationProducts.find(product => product.id === kind)?.label
  return label ? t(label) : kind
}


const activeView = inject('activeView', ref('ai'))
const navigationGeneration = inject('navigationGeneration', ref(0))
const openMainTarget = inject('openMainTarget', async () => false)
const isWorkbench = computed(() => true)
const dispatchWorkbench = inject('openWorkbenchAction', async () => false)
const toggleList = inject('toggleList')
const isMobile = inject('isMobile', ref(false))
const newAgentSession = inject('newAgentSession')
const creating = inject('creatingAgentSession', ref(false))
const creation = inject('agentCreation', ref(null))
const pendingFor = rootId => creation.value && creation.value.phase !== 'error' && !creation.value.sessionId && creation.value.parentSessionId === rootId
function closeSessionMenu(event) {
  const menu = event?.currentTarget?.closest?.('details')
  if (menu) { menu.open = false; if (event.type === 'keydown') menu.querySelector('summary')?.focus() }
}
const newDisabled = computed(() => creating.value || agentStore.streaming || agentStore.switching)
const modifier = /Mac|iPad|iPhone/.test(globalThis.navigator?.platform || '') ? '⌘' : 'Ctrl+'

const searchQuery = ref(''), sectionView = ref('all'), workspaceView = ref('list'), taskFilter = ref('all')
const collapsedRoots = ref(new Set()), workspaceExpanded = ref(false), terminalGuide = ref(''), selectedRunKey = ref(null)
const localTerminalExpanded = ref(false), remoteTerminalExpanded = ref(false)
const feedback = ref('')
const filterTabs = computed(() => [
  { key: 'all', label: t('tab.all') },
  { key: 'pulse', label: t('tab.pulse') },
  { key: 'quire', label: t('tab.quire') },
  { key: 'splice', label: t('tab.splice') }
])
let actionGeneration = 0, listAlive = true, ownedConfirmation = null
function closeOwnedConfirmation() { if (ownedConfirmation) { ownedConfirmation = null; ElMessageBox.close?.() } }
watch(() => [navigationGeneration.value, activeView.value, agentStore.sessionId, user.currentUser?.id, user.currentUser, user.token], () => { ++actionGeneration; cancelTerminalStripDrag(); terminalStore.cancelLocalSessionOpen(); feedback.value = ''; selectedRunKey.value = null; closeOwnedConfirmation() }, { flush: 'sync' })
onBeforeUnmount(() => { window.removeEventListener('blur', cancelTerminalStripDrag); cancelTerminalStripDrag(); stopTerminalObserving(); terminalStore.cancelLocalSessionOpen(); listAlive = false; ++actionGeneration; terminalStore.clearSelectedTargetEvents(); closeOwnedConfirmation() })
function actionTicket() { return { generation: actionGeneration, account: user.captureSession(), sid: agentStore.sessionId, view: activeView.value } }
function actionCurrent(ticket) {
  const now = user.captureSession(), account = ticket.account
  return listAlive && ticket.generation === actionGeneration && ticket.sid === agentStore.sessionId && ticket.view === activeView.value &&
    now.revision === account.revision && now.owner === account.owner && now.token === account.token && now.storedToken === account.storedToken && now.storedUser === account.storedUser
}
async function openAction(action) {
  const ticket = actionTicket()
  if (!listAlive || activeView.value !== 'ai' || !user.isLoggedIn) return
  try {
    const opened = await dispatchWorkbench(action, { ownerId: ticket.account.owner, sessionId: ticket.sid })
    if (actionCurrent(ticket) && !opened) feedback.value = t('actionUnavailable')
  } catch (error) { if (actionCurrent(ticket)) feedback.value = error?.message || globalT('common.failed') }
}
const hasSearchQuery = computed(() => Boolean(searchQuery.value.trim()))
const loadedFiles = computed(() => workspace.sessionId === agentStore.sessionId ? workspace.attachments : [])
const loadedTasks = computed(() => workspace.sessionId === agentStore.sessionId ? workspace.tasks : [])
const completedTasks = computed(() => loadedTasks.value.filter(task => task.status === 'done').length)
const taskProgressPct = computed(() => loadedTasks.value.length > 0 ? Math.round((completedTasks.value / loadedTasks.value.length) * 100) : 0)
const matchesQuery = text => !searchQuery.value.trim() || String(text || '').toLowerCase().includes(searchQuery.value.trim().toLowerCase())
const visibleTasks = computed(() => loadedTasks.value.filter(task => (taskFilter.value === 'all' || task.status === taskFilter.value) && matchesQuery(task.title)))
const visibleFiles = computed(() => loadedFiles.value.filter(file => matchesQuery(file.fileName)))
const taskStateLabel = state => t('taskState.' + (['pending','done'].includes(state) ? state : 'unknown'))
const scopeSummaryText = computed(() => {
  const targets = workspace.scopeSelection?.targets
  return Array.isArray(targets) && targets.length ? t('scopeTargetsCount', { n: targets.length }) : t('scopePrivateOnly')
})
function cycleTaskFilter() { const states = ['all','pending','done']; taskFilter.value = states[(states.indexOf(taskFilter.value) + 1) % states.length] }
function ensureWorkspaceLoaded() {
  if (agentStore.sessionId && workspace.sessionId !== agentStore.sessionId) workspace.load(agentStore.sessionId).catch(() => {})
}
watch(sectionView, next => {
  if (next === 'splice') { workspaceExpanded.value = true; ensureWorkspaceLoaded() }
})
watch(hasSearchQuery, active => {
  if (active) { workspaceExpanded.value = true; ensureWorkspaceLoaded() }
})
function toggleWorkspaceSection() {
  workspaceExpanded.value = !workspaceExpanded.value
  if (workspaceExpanded.value) ensureWorkspaceLoaded()
}
function toggleLocalTerminalSection() { localTerminalExpanded.value = !localTerminalExpanded.value }
function toggleRemoteTerminalSection() { remoteTerminalExpanded.value = !remoteTerminalExpanded.value }
async function onSelectTerminalTarget(target, group) {
  if (!listAlive || activeView.value !== 'ai' || !user.isLoggedIn || terminalStore.locationOfTarget(target) !== group) return false
  const ticket = actionTicket()
  terminalGuide.value = group
  if (terminalStore.selectTarget(target) !== target.targetId) { feedback.value = t('actionUnavailable'); return false }
  try {
    const loaded = await terminalStore.loadTargetEvents(target)
    if (!actionCurrent(ticket)) return false
    if (terminalStore.selectedTargetId !== target.targetId) {
      if (terminalStore.error) feedback.value = terminalStore.error === 'TERMINAL_TARGET_BINDING_REQUIRED'
        ? t(terminalStore.error) : terminalStore.error
      return false
    }
    feedback.value = terminalStore.eventsError || terminalStore.error || (loaded ? '' : t('actionUnavailable'))
    return loaded && !terminalStore.eventsError
  } catch (error) {
    if (actionCurrent(ticket)) feedback.value = error?.message || t('terminalUnavailable')
    return false
  }
}
async function onCheckMonitor() {
  if (sectionView.value !== 'all' && sectionView.value !== 'splice') sectionView.value = 'splice'
  terminalGuide.value = 'local'
  localTerminalExpanded.value = true
  await terminalStore.refresh()
}
async function onOpenTerminalDock() {
  sectionView.value = 'splice'
  terminalGuide.value = terminalStore.remoteTargets.length && !terminalStore.localTargets.length ? 'remote' : 'local'
  if (terminalGuide.value === 'local') localTerminalExpanded.value = true
  if (terminalGuide.value === 'remote') remoteTerminalExpanded.value = true
  await terminalStore.refresh()
}
const selectedLocalTarget = computed(() => terminalStore.localTargets.find(item => item.targetId === terminalStore.selectedTargetId) || terminalStore.localTargets[0] || null)
const selectedRemoteTarget = computed(() => terminalStore.remoteTargets.find(item => item.targetId === terminalStore.selectedTargetId) || terminalStore.remoteTargets[0] || null)
function targetDisplayName(target) { return target?.name || target?.externalSessionId || target?.kind || target?.targetId || t('unwiredShort') }
function targetMetaLine(target) { return [target?.hostName || target?.hostId, target?.kind, target?.location].filter(Boolean).join(' · ') }
function targetStateLabel(target) {
  if (!target) return t('unwiredShort')
  if (target.taskState === 'unsupported' || target.unsupportedReason) return t('claudeUnsupported')
  return [target.connectionState, target.taskState].filter(Boolean).join(' · ')
}
function terminalDotClass(target) {
  if (!target) return ''
  if (target.taskState === 'unsupported' || target.unsupportedReason) return 'is-warn'
  return target.connectionState === 'connected' ? 'is-online' : ''
}
function resolveTargetGuide(selectedTarget, targets, serviceState, labels) {
  if (serviceState === 'disabled') return labels.disabled
  if (serviceState === 'unauthorized') return labels.unauthorized
  if (selectedTarget) {
    if (selectedTarget.unsupportedReason) return selectedTarget.unsupportedReason
    if (selectedTarget.taskState === 'unsupported') return labels.unsupported
    return labels.ready
  }
  return targets.length ? labels.ready : labels.empty
}
const nativeLocalGuideText = computed(() => t('localNativeConsentReminder') + ' ' + t('localResumeBoundary'))
const localTerminalStatusText = computed(() => {
  const connected = terminalStore.localTargets.filter(item => item.connectionState === 'connected' && item.taskState !== 'unsupported' && !item.unsupportedReason).length
  if (connected > 0) return t('connectedTargetsCount', { n: connected })
  if (terminalStore.localTargets.some(item => item.taskState === 'unsupported' || item.unsupportedReason)) return t('claudeUnsupported')
  if (terminalStore.serviceState === 'disabled') return t('terminalServiceDisabled')
  if (terminalStore.serviceState === 'unauthorized') return t('terminalUnauthorized')
  if (terminalStore.serviceState === 'unavailable') return t('terminalUnavailable')
  return t('localObserverNotConnected')
})
const localGuideText = computed(() => resolveTargetGuide(selectedLocalTarget.value, terminalStore.localTargets, terminalStore.serviceState, {
  disabled: t('localGuideDisabled'), unauthorized: t('localGuideUnauthorized'), unsupported: t('localGuideUnsupported'), ready: t('localGuideReady'), empty: t('localGuideEmpty')
}))
const remoteStatusText = computed(() => {
  const connected = terminalStore.remoteTargets.filter(item => item.connectionState === 'connected' && item.taskState !== 'unsupported' && !item.unsupportedReason).length
  if (connected > 0) return t('connectedTargetsCount', { n: connected })
  if (terminalStore.remoteTargets.some(item => item.taskState === 'unsupported' || item.unsupportedReason)) return t('claudeUnsupported')
  if (terminalStore.serviceState === 'disabled') return t('terminalServiceDisabled')
  if (terminalStore.serviceState === 'unauthorized') return t('terminalUnauthorized')
  if (terminalStore.serviceState === 'unavailable') return t('terminalUnavailable')
  return t('remoteDisconnected')
})
const remoteGuideText = computed(() => resolveTargetGuide(selectedRemoteTarget.value, terminalStore.remoteTargets, terminalStore.serviceState, {
  disabled: t('remoteGuideDisabled'), unauthorized: t('remoteGuideUnauthorized'), unsupported: t('remoteGuideUnsupported'), ready: t('remoteGuideReady'), empty: t('remoteGuideEmpty')
}))
const remoteHasExtendedDiagnostic = computed(() => Boolean(
  remoteGuideText.value.length > 64 ||
  selectedRemoteTarget.value?.unsupportedReason ||
  terminalStore.eventsError ||
  terminalStore.error
))
const monitorButtonText = computed(() => terminalStore.loading ? t('checking') : terminalStore.localMonitorActive ? t('monitorActive') : t('enableMonitor'))
const terminalDockTitle = computed(() => `${t('terminalDock')} (${t('onlineCount', { n: terminalStore.onlineCount })})`)
const enabledMcpCount = computed(() => String(workspace.mcp.owner) === String(user.currentUser?.id) ? workspace.mcp.servers.filter(server => server.enabled).length : 0)
const artifactCount = computed(() => agentStore.messages.reduce((n, msg) => n + (msg.artifacts?.length || 0), 0))
const searchInput = ref(null)
const focusSearch = () => searchInput.value?.focus()
const focusSignal = inject('agentHistoryFocusSignal', ref(0))
// Only an explicit request moves the caret. Mounting the pane (e.g. after switching
// sections) must leave focus wherever the user had it.
watch(focusSignal, focusSearch, { flush: 'post' })
onMounted(() => {
  window.addEventListener('blur', cancelTerminalStripDrag)
  // A focus request that arrived before this pane existed is served by the watcher
  // above once the signal changes; taking focus here would also fire on an ordinary
  // visit, pulling the caret out of whatever the user was in.
  const ticket = actionTicket()
  agentStore.loadSessions().catch(err => { if (actionCurrent(ticket)) ElMessage.error(err.message || globalT('common.failed')) })
  if (!providersStore.loading && (!providersStore.loaded || providersStore.lastError)) void providersStore.fetchAll()
})

function titleOf(s) { return s?.title || globalT('agent.history.untitled') }
function previewOf(s) {
  const transcript = s.sessionId === agentStore.sessionId ? agentStore.messages : agentStore.messagesBySessionId[s.sessionId]
  const last = transcript?.findLast(m => typeof m.content === 'string' && m.content.trim())
  return last?.content.trim().replace(/\s+/g, ' ').slice(0, 160) || ''
}
function createdLabel(s) {
  return s.createdAt && dayjs(s.createdAt).isValid()
    ? globalT('agent.history.createdAt', { time: settings.format(s.createdAt, 'YYYY-MM-DD HH:mm') }) : ''
}
function childSessionPreviewText(s) {
  if (s.deletePending) return t('deletePending')
  if (s.scopeUnavailable) return t('scopeUnavailable')
  return previewOf(s) || createdLabel(s)
}
function childSessionTooltip(s) {
  const detail = childSessionPreviewText(s)
  return detail ? `${titleOf(s)} — ${detail}` : titleOf(s)
}
function formatTime(time) {
  if (!time || !dayjs(time).isValid()) return ''
  const d = dayjs(time)
  // Settings → 时间显示格式 applies to every timestamp, this list included.
  return settings.format(time, d.isSame(dayjs(), 'day') ? 'HH:mm' : d.isSame(dayjs(), 'year') ? 'MM-DD' : 'YYYY-MM-DD')
}
function formatRunClock(time) {
  if (!time || !dayjs(time).isValid()) return t('unwiredShort')
  return settings.format(time, 'HH:mm')
}

// Sorting depends only on metadata, not selection, text deltas or the filter.
const orderedSessions = computed(() => [...agentStore.sessions].sort((a, b) =>
  (Date.parse(b.updatedAt) || 0) - (Date.parse(a.updatedAt) || 0)))
const matchedSessions = computed(() => {
  const query = searchQuery.value.trim().toLowerCase()
  return query ? orderedSessions.value.filter(s => {
    const transcript = s.sessionId === agentStore.sessionId ? agentStore.messages : agentStore.messagesBySessionId[s.sessionId]
    return titleOf(s).toLowerCase().includes(query) || previewOf(s).toLowerCase().includes(query) ||
      (isWorkbench.value && transcript?.some(msg => typeof msg.content === 'string' && msg.content.toLowerCase().includes(query)))
  }) : orderedSessions.value
})
const sessionIndex = computed(() => new Map(agentStore.sessions.map(s => [s.sessionId, s])))
function hierarchyOf(session) {
  if (!session) return null
  const seen = new Set(); let node = session, depth = 0
  while (node.parentSessionId != null) {
    if (seen.has(node.sessionId) || ++depth > 8) return null
    seen.add(node.sessionId); node = sessionIndex.value.get(node.parentSessionId)
    if (!node) return null
  }
  return { root: node, depth }
}
const childrenByRoot = computed(() => {
  const groups = new Map()
  for (const session of orderedSessions.value) {
    const hierarchy = hierarchyOf(session)
    if (!hierarchy || !hierarchy.depth) continue
    const id = hierarchy.root.sessionId
    if (!groups.has(id)) groups.set(id, [])
    groups.get(id).push({ session, depth: hierarchy.depth })
  }
  return groups
})
const childrenOf = id => childrenByRoot.value.get(id) || []
const rootSessions = computed(() => {
  const matches = new Set(matchedSessions.value.map(s => s.sessionId))
  return orderedSessions.value.filter(s => s.parentSessionId == null && (matches.has(s.sessionId) || childrenOf(s.sessionId).some(child => matches.has(child.session.sessionId))))
})
const currentRootId = computed(() => hierarchyOf(agentStore.activeSession)?.root.sessionId || null)
const orphanSessions = computed(() => agentStore.sessions.filter(s => !hierarchyOf(s)))
const deleting = sid => agentStore.isDeletingSession?.(sid) || false
function isRootExpanded(rootId) { return hasSearchQuery.value ? true : !collapsedRoots.value.has(rootId) }
function toggleRootExpanded(rootId) {
  const next = new Set(collapsedRoots.value)
  if (next.has(rootId)) next.delete(rootId)
  else next.add(rootId)
  collapsedRoots.value = next
}
function onNewRoot() { if (!newDisabled.value) return newAgentSession?.() }
function onNewChild(root) {
  if (!newDisabled.value && !deleting(root.sessionId) && root.parentSessionId == null) return newAgentSession?.({ parentSessionId: root.sessionId })
}
const activePreview = computed(() => previewOf({ sessionId: agentStore.sessionId }))
const activeMessage = computed(() => {
  const messages = agentStore.messages
  return (agentStore.streaming && messages.findLast(m => m.role === 'assistant' && m.status === 'streaming')) || messages.findLast(m => m.role === 'assistant')
})
const activeHeatmapCapacity = computed(() =>
  sectionView.value === 'pulse' ? HEATMAP_CAPACITY_RUN : HEATMAP_CAPACITY_FUSED
)
const telemetry = computed(() => collectWorkbenchTelemetry({
  activeMessages: agentStore.messages,
  activeSessionId: agentStore.sessionId,
  activeOwner: user.currentUser?.id ?? null,
  streaming: agentStore.streaming,
  selectedRunKey: sectionView.value === 'pulse' ? selectedRunKey.value : null,
  heatmapCapacity: activeHeatmapCapacity.value,
  processSamples: null
}))
const selectedRun = computed(() => telemetry.value.selectedRun)
const fallbackRunView = computed(() => {
  if (selectedRun.value || telemetry.value.isInspectingHistory) return null
  const m = activeMessage.value
  if (!m?.runId) return null
  return buildRunView(m.trace || [], {
    live: agentStore.streaming && m.status === 'streaming',
    status: m.finishReason || m.status,
    usage: m.usage,
    sources: m.sources
  })
})
const selectedRunSteps = computed(() => selectedRun.value?.steps || [])
const activeRunStatus = computed(() => selectedRun.value?.status || fallbackRunView.value?.summary?.status || (agentStore.streaming ? 'running' : 'idle'))
function statusToneOf(status) {
  if (status === 'done' || status === 'running') return 'is-ok'
  if (['error', 'interrupted', 'cancelled', 'limited', 'partial', 'stop_requested'].includes(status)) return 'is-warn'
  return 'is-idle'
}
const runStatusTone = computed(() => statusToneOf(activeRunStatus.value))
const selectedProvider = computed(() => providersStore.getById(agentStore.activeProviderId) || providersStore.defaultProvider)
const modelLabel = computed(() => selectedRun.value?.model || fallbackRunView.value?.meta?.model || '')
const latency = computed(() => selectedRun.value?.latestModelMs ?? null)
const canonicalUsage = computed(() => {
  if (selectedRun.value?.usage) return selectedRun.value.usage
  const u = fallbackRunView.value ? activeMessage.value?.usage : null
  if (u?.usageReported === true && Number.isFinite(u.inputTokens)) return { inputTokens: Math.round(u.inputTokens), partial: false }
  return null
})
const usageDisplayText = computed(() => {
  const usage = canonicalUsage.value
  if (!usage) return t('notReported')
  if (usage.inputTokens == null) {
    if (usage.stalePriorReceipt && usage.priorReceipt?.inputTokens != null) {
      return t('priorReceiptIncomplete', { tokens: `${usage.priorReceipt.inputTokens.toLocaleString()} tokens` })
    }
    return t('notReported')
  }
  return `${usage.inputTokens.toLocaleString()} tokens${usage.partial ? t('partialSuffix') : ''}`
})
function formatCompactTokens(usage) {
  if (!usage) return t('unwiredShort')
  const count = usage.inputTokens ?? usage.totalTokens
  if (count == null) return t('unwiredShort')
  const compact = count >= 1000 ? `${(count / 1000).toFixed(1)}k` : String(count)
  return usage.partial ? `${compact}*` : compact
}
const kbSources = computed(() => selectedRun.value?.kbSources || fallbackRunView.value?.sources?.filter(s => s.kind === 'knowledge') || [])
// Strictly resolve historical/selected run KB from actual run metadata (linkedKbId / kbSources);
// never borrow the workspace's current knowledgeStore.activeKb as fake historical usage.
const selectedRunKbLabel = computed(() => {
  const used = selectedRun.value?.linkedKbId || (fallbackRunView.value ? activeMessage.value?.linkedKbId : null)
  if (used) return knowledgeStore.kbs.find(kb => kb.kbId === used)?.name || used
  const sourceKb = kbSources.value.find(source => source.kbName || source.kbId)
  if (!sourceKb) return ''
  return sourceKb.kbName || knowledgeStore.kbs.find(kb => kb.kbId === sourceKb.kbId)?.name || sourceKb.kbId || ''
})
const workspaceKbLabel = computed(() => knowledgeStore.activeKb?.name || knowledgeStore.activeKbId || '')
const workspaceKbSelectionText = computed(() => workspaceKbLabel.value ? t('currentKnowledgeSelection', { name: workspaceKbLabel.value }) : '')
const telemetrySub = computed(() => {
  const completed = selectedRun.value?.lastCompletedModel
  if (latency.value == null && completed) {
    return t('lastCompletedCall', { model: completed.model || t('modelUnknown'), ms: completed.ms.toLocaleString() })
  }
  if (kbSources.value.length) return t('kbSources', kbSources.value.length)
  return selectedRunKbLabel.value || globalT('agent.knowledge.selectorNone')
})
function selectHistoryRun(key) {
  // Strictly read-only inspection: never mutates sessionId, composer state, or triggers send/retry/resume.
  selectedRunKey.value = telemetry.value.liveRun?.key === key ? null : key
}
function stepDotClass(step) {
  if (step.reused) return 'is-reused'
  return statusToneOf(step.state)
}
function stepDisplayTitle(step) {
  const phaseKey = `phase.${step.kind}`
  const localizedPhase = t(phaseKey) !== phaseKey ? t(phaseKey) : step.kind
  if (step.kind === 'tool' && step.title && step.title !== 'tool') return `${localizedPhase} · ${step.title}`
  if (step.kind === 'model' && step.model) return `${localizedPhase} · ${step.model}`
  return step.title && step.title !== step.kind ? step.title : localizedPhase
}
function stepMetaText(step) {
  const parts = []
  if (step.agentId) parts.push(step.agentId)
  if (step.iteration != null) parts.push(`#${step.iteration}`)
  if (step.reused) parts.push(t('reusedTag'))
  if (step.state && step.state !== 'done') parts.push(t('state.' + (step.state || 'unknown')))
  return parts.join(' · ')
}

let selectionRequest = 0
async function onSelect(sid) {
  if (!listAlive || activeView.value !== 'ai' || !user.isLoggedIn || creating.value || agentStore.switching || !sid) return
  externalTerminal.select(null)
  externalTerminal.clearSelectedTargetEvents()
  const request = ++selectionRequest, account = user.captureSession(), previous = agentStore.sessionId
  // The owned list is an explicit target even when the sid is unchanged. Main commits
  // the AI route first, then mounts the sole new canvas and preserves cache-first history.
  const pending = openMainTarget({ kind: 'agent', sessionId: sid })
  const generation = navigationGeneration.value
  try {
    const opened = await pending, now = user.captureSession()
    if (opened && listAlive && request === selectionRequest && generation === navigationGeneration.value && agentStore.sessionId === sid &&
      now.revision === account.revision && now.owner === account.owner && now.token === account.token && now.storedToken === account.storedToken && now.storedUser === account.storedUser && previous !== sid) {
      ElMessage.success(globalT('agent.history.switched', { name: titleOf(agentStore.activeSession) }))
    }
  } catch (err) {
    const now = user.captureSession()
    if (listAlive && request === selectionRequest && generation === navigationGeneration.value && now.revision === account.revision && now.owner === account.owner &&
      now.token === account.token && now.storedToken === account.storedToken && now.storedUser === account.storedUser) ElMessage.error(err?.message || globalT('common.failed'))
  }
}

async function onRename(s) {
  const ticket = actionTicket(), confirmation = {}
  if (!actionCurrent(ticket) || activeView.value !== 'ai' || ownedConfirmation) return
  ownedConfirmation = confirmation
  let next
  try {
    const result = await ElMessageBox.prompt(
      globalT('agent.history.renamePrompt'), globalT('agent.history.rename'), {
        confirmButtonText: globalT('common.confirm'), cancelButtonText: globalT('common.cancel'),
        inputValue: s.title || '', inputValidator: v => !!v?.trim(), inputErrorMessage: globalT('agent.history.renameRequired'), customClass: isWorkbench.value ? 'wb-overlay wb-session-confirm' : ''
      }
    )
    next = result.value.trim()
  } catch { return }
  finally { if (ownedConfirmation === confirmation) ownedConfirmation = null }
  if (!actionCurrent(ticket)) return
  try {
    await agentStore.renameSession(s.sessionId, next)
    if (actionCurrent(ticket)) ElMessage.success(globalT('agent.history.renamed'))
  } catch (err) { if (actionCurrent(ticket)) ElMessage.error(err.message || globalT('common.failed')) }
}

async function onDelete(s) {
  const ticket = actionTicket(), confirmation = {}, account = user.captureSession()
  const feedbackCurrent = () => listAlive && activeView.value === 'ai' && sameAccountSession(account, user.captureSession())
  if (!actionCurrent(ticket) || activeView.value !== 'ai' || ownedConfirmation || deleting(s.sessionId)) return
  if (agentStore.sessions.some(child => child.parentSessionId === s.sessionId)) { ElMessage.warning(globalT('agent.history.deleteChildrenFirst')); return }
  ownedConfirmation = confirmation
  try {
    await ElMessageBox.confirm(globalT('agent.history.deleteConfirm', { name: titleOf(s) }), globalT('common.delete'), {
      confirmButtonText: globalT('common.confirm'), cancelButtonText: globalT('common.cancel'), type: 'warning',
      customClass: 'wb-overlay wb-session-confirm', modalClass: 'wb-session-confirm-backdrop'
    })
  } catch { return }
  finally { if (ownedConfirmation === confirmation) ownedConfirmation = null }
  if (!actionCurrent(ticket) || deleting(s.sessionId)) return
  try {
    const deleted = await agentStore.deleteSession(s.sessionId)
    // Deleting this sid intentionally invalidates the display ticket, not this operation's feedback.
    if (deleted && feedbackCurrent()) ElMessage.success(globalT('agent.history.deleted'))
  } catch (err) {
    if (!feedbackCurrent()) return
    const code = err?.response?.data?.code || err?.code
    const message = err?.response?.data?.message || err?.message || globalT('common.failed')
    ElMessage.error(/non-leaf/i.test(message) ? globalT('agent.history.deleteChildrenFirst')
      : code === 'AGENT_STREAM_40901' ? globalT('agent.history.stopBeforeDelete') : message)
  }
}
</script>

<style scoped>
:global(.wb-session-confirm-backdrop) { z-index: 12019 !important; }
:global(.wb-session-confirm) { z-index: 12020 !important; }
.wb-root-group + .wb-root-group { margin-top: 8px; }
.wb-creation-row { display:flex; align-items:center; gap:8px; min-height:44px; padding:8px; color:var(--wb-text-muted); font-size:11px; }
.icon-button { @apply inline-flex h-8 w-8 shrink-0 items-center justify-center rounded-md text-on-surface-variant hover:bg-surface-container-high; }
.icon-button > span { font-size: 16px; }
.section-label { @apply mb-1 px-2 font-code text-[11px] uppercase tracking-wider text-on-surface-variant; }
.stamp { @apply shrink-0 font-code text-[10px] text-on-surface-variant; }
.agent-history :is(button, input):focus-visible:not(:where(input[type='search'])) { outline: none; box-shadow: none; background: var(--wb-surface-hover); }
.agent-history button:disabled { cursor: default; opacity: .55; }
.agent-history input[type='search']::-webkit-search-cancel-button { display: none; }
.session-scroll { scrollbar-width: thin; }
@media (max-width: 768px), (pointer: coarse), (any-pointer: coarse) { .icon-button { min-width: 44px; min-height: 44px; } }
@media (max-width: 768px), (max-width: 1024px) and (max-height: 480px) and (pointer: coarse), (any-pointer: coarse) { .agent-history input { font-size: 16px; } .agent-history button { min-height: 44px; } }


/* Card 1: Workspace collapsible summary chevron & bounded CLI session cards */
.wb-splice-summary-btn { display: inline-flex; align-items: center; gap: 4px; }
.wb-summary-chevron { width: 13px; height: 13px; flex-shrink: 0; transition: transform 120ms ease; }
.wb-summary-chevron.is-collapsed { transform: rotate(-90deg); }
.wb-local-view { border-top: 1px solid var(--wb-border-soft); padding-top: 8px; margin-top: 2px; }
.wb-ws-cli-list { grid-column: 1 / -1; max-height: 184px; overflow-y: auto; display: flex; flex-direction: column; gap: 6px; }
.local-cli-workspace {
  display: flex;
  flex-direction: column;
  align-items: stretch;
  gap: 4px;
  padding: 8px 9px;
  border: 1px solid var(--nx-border-subtle);
  border-radius: 8px;
  background: var(--nx-surface-card);
  min-width: 0;
}
.local-cli-ws-head { display: flex; align-items: center; justify-content: space-between; gap: 6px; min-width: 0; }
.local-cli-ws-id {
  display: block;
  font: 500 10.5px/15px var(--wb-mono);
  color: var(--nx-text-primary);
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}
.local-cli-ws-cwd {
  font-family: var(--wb-mono);
  color: var(--nx-text-secondary);
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}
.local-cli-ws-source { color: var(--nx-text-muted); }

/* Shared CLI product icon, tags, and monochrome button geometry */
.wb-cli-svg { width: 13px; height: 13px; flex-shrink: 0; color: var(--nx-text-secondary); }
.wb-cli-product-tag {
  display: inline-flex;
  align-items: center;
  gap: 5px;
  min-width: 0;
  font-size: 11.5px;
  line-height: 16px;
  font-weight: 600;
  color: var(--nx-text-strong);
}
.wb-cli-state-chip {
  display: inline-flex;
  align-items: center;
  gap: 4px;
  flex-shrink: 0;
  padding: 1px 6px;
  border-radius: 9999px;
  border: 1px solid var(--nx-border-subtle);
  background: var(--wb-inset-bg);
  font-size: 10px;
  line-height: 14px;
  color: var(--nx-text-secondary);
}

/* Card 2: Local External Terminals — Reference Monochrome Card Geometry */
[data-terminal-group='local'] {
  padding: 10px 12px;
  gap: 8px;
  border-radius: 12px;
  background: var(--nx-surface-card);
}
.wb-local-product-strip-wrap {
  display: flex;
  align-items: center;
  gap: 4px;
  width: 100%;
  min-width: 0;
  max-width: 100%;
}
.wb-local-product-strip {
  flex: 1 1 0%;
  width: 0;
  min-width: 0;
  max-width: 100%;
  display: flex;
  align-items: center;
  gap: 6px;
  overflow-x: auto;
  overflow-y: hidden;
  overscroll-behavior-x: contain;
  scroll-behavior: smooth;
  scrollbar-width: none;
  -ms-overflow-style: none;
  padding-bottom: 2px;
}
.wb-local-product-strip::-webkit-scrollbar { display: none; width: 0; height: 0; }
.wb-local-product-strip, .wb-remote-pills { cursor: grab; user-select: none; }
.wb-local-product-strip .wb-local-product-pill, .wb-remote-pills .wb-term-pill { cursor: grab; }
.wb-local-product-strip.is-dragging, .wb-remote-pills.is-dragging { scroll-behavior: auto; cursor: grabbing; }
.wb-local-product-strip.is-dragging button, .wb-remote-pills.is-dragging button { cursor: grabbing; }
.wb-local-product-pill {
  flex: 0 0 auto;
  display: inline-flex;
  align-items: center;
  gap: 5px;
  padding: 4px 8px;
  border: 1px solid var(--nx-border-subtle);
  border-radius: 8px;
  background: var(--wb-inset-bg);
  color: var(--nx-text-secondary);
  font-size: 11.5px;
  line-height: 16px;
  font-weight: 500;
  white-space: nowrap;
  cursor: pointer;
  transition: background-color 120ms ease, border-color 120ms ease, color 120ms ease;
}
.wb-local-product-pill:hover {
  color: var(--nx-text-strong);
  border-color: var(--nx-border-hover);
  background: var(--nx-surface-hover);
}
.wb-local-product-pill.is-active {
  background: var(--nx-surface-active);
  border-color: var(--nx-primary);
  color: var(--nx-text-strong);
}
.wb-local-product-pill.is-active .wb-cli-svg { color: var(--nx-text-strong); }
.wb-local-product-pill.is-unsupported { opacity: .78; }
.wb-local-product-name { white-space: nowrap; }
.wb-local-product-count {
  padding: 0 4px;
  border-radius: 9999px;
  border: 1px solid var(--nx-border);
  background: var(--nx-surface-card);
  color: var(--nx-text-primary);
  font-size: 10px;
  line-height: 14px;
  font-variant-numeric: tabular-nums;
}
[data-terminal-group='local'] .wb-online-dot.is-armed {
  border-color: var(--nx-text-secondary);
  background: var(--nx-text-muted);
  opacity: .9;
}
[data-terminal-group='local'] .wb-online-dot.is-unsupported {
  border-style: dashed;
  border-color: var(--nx-text-subtle);
  background: transparent;
  opacity: .75;
}

.wb-local-detail-row {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
  padding-top: 6px;
  border-top: 1px solid var(--nx-border-subtle);
  min-width: 0;
}
.wb-local-detail-cmd {
  display: inline-flex;
  align-items: center;
  gap: 5px;
  min-width: 0;
  flex: 1 1 auto;
}
.wb-local-detail-cmd-text {
  font: 500 10.5px/15px var(--wb-mono);
  color: var(--nx-text-muted);
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}
.wb-local-filter-reset {
  flex-shrink: 0;
  padding: 1px 5px;
  border: 1px solid var(--nx-border);
  border-radius: 4px;
  background: var(--wb-inset-bg);
  color: var(--nx-text-secondary);
  font-size: 10px;
  line-height: 14px;
  cursor: pointer;
}
.wb-local-filter-reset:hover { color: var(--nx-text-strong); border-color: var(--nx-border-hover); }
.wb-local-detail-right {
  display: inline-flex;
  align-items: center;
  gap: 6px;
  flex-shrink: 0;
  max-width: 65%;
  min-width: 0;
}
.wb-local-detail-status {
  font-size: 11px;
  line-height: 15px;
  color: var(--nx-text-muted);
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}
.wb-local-config-toggle {
  flex-shrink: 0;
  display: inline-flex;
  align-items: center;
  gap: 3px;
  padding: 2px 6px;
  border: 1px solid var(--nx-border-subtle);
  border-radius: 6px;
  background: var(--wb-inset-bg);
  color: var(--nx-text-secondary);
  font-size: 10.5px;
  line-height: 15px;
  font-weight: 500;
  cursor: pointer;
  transition: background-color 120ms ease, color 120ms ease, border-color 120ms ease;
}
.wb-local-config-toggle:hover {
  color: var(--nx-text-strong);
  border-color: var(--nx-border-hover);
  background: var(--nx-surface-hover);
}

/* Authorization & Scope Panel + Live Session Cards */
.wb-local-obs-shell { display: flex; flex-direction: column; gap: 6px; min-width: 0; }
.wb-local-auth-panel {
  display: flex;
  flex-direction: column;
  gap: 7px;
  padding: 9px 10px;
  border: 1px solid var(--nx-border-subtle);
  border-radius: 9px;
  background: var(--wb-inset-bg);
  min-width: 0;
}
.wb-local-auth-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 6px;
  min-width: 0;
}
.wb-local-auth-head strong { font-size: 11.5px; line-height: 16px; font-weight: 600; color: var(--nx-text-strong); }
.wb-local-state-pill {
  padding: 1px 6px;
  border-radius: 9999px;
  border: 1px solid var(--nx-border);
  background: var(--nx-surface-card);
  font: 500 10px/14px var(--wb-mono);
  color: var(--nx-text-muted);
  flex-shrink: 0;
}
.wb-local-consent-callout {
  margin: 0;
  padding: 5px 8px;
  border-left: 2px solid var(--nx-primary);
  border-radius: 0 6px 6px 0;
  background: var(--nx-surface-card);
  color: var(--nx-text-secondary);
  font-size: 11px;
  line-height: 1.5;
}
.local-product-options { display: flex; flex-direction: column; gap: 4px; }
.local-product-option-row,
.local-workspace-consent-row {
  padding: 5px 8px;
  border: 1px solid var(--nx-border-subtle);
  border-radius: 7px;
  background: var(--nx-surface-card);
}
.local-product-option-row.is-unsupported { opacity: .78; }
.local-product-opt-name { font-weight: 600; color: var(--nx-text-primary); margin-right: 6px; }
.local-product-opt-status { font-size: 10.5px; color: var(--nx-text-muted); }

[data-purpose='local-session-observation'] :deep(.el-checkbox) {
  height: auto;
  width: 100%;
  margin-right: 0;
  align-items: flex-start;
  --el-checkbox-checked-bg-color: var(--nx-primary);
  --el-checkbox-checked-input-border-color: var(--nx-primary);
  --el-checkbox-checked-text-color: var(--nx-text-primary);
  --el-checkbox-checked-icon-color: var(--nx-on-primary);
  --el-checkbox-input-border-color-hover: var(--nx-primary);
  --el-checkbox-bg-color: var(--nx-surface-card);
  --el-checkbox-text-color: var(--nx-text-secondary);
}
[data-purpose='local-session-observation'] :deep(.el-checkbox__input) { margin-top: 2px; }
[data-purpose='local-session-observation'] :deep(.el-checkbox__label) {
  white-space: normal;
  font-size: 11px;
  line-height: 1.45;
  overflow-wrap: anywhere;
}

.wb-local-auth-actions { display: flex; flex-wrap: wrap; gap: 6px; }
[data-purpose='local-session-observation'] :deep(.el-button),
.local-cli-workspace :deep(.el-button) {
  margin-left: 0;
  height: auto;
  min-height: 26px;
  padding: 4px 10px;
  border-radius: 7px;
  font-size: 11px;
  line-height: 15px;
  font-weight: 500;
  --el-button-bg-color: var(--nx-surface-card);
  --el-button-border-color: var(--nx-border);
  --el-button-text-color: var(--nx-text-primary);
  --el-button-hover-bg-color: var(--nx-surface-hover);
  --el-button-hover-border-color: var(--nx-border-hover);
  --el-button-hover-text-color: var(--nx-text-strong);
  --el-button-active-bg-color: var(--nx-surface-active);
  --el-button-active-border-color: var(--nx-primary);
  --el-button-active-text-color: var(--nx-text-strong);
  --el-button-disabled-bg-color: var(--wb-inset-bg);
  --el-button-disabled-border-color: var(--nx-border-subtle);
  --el-button-disabled-text-color: var(--nx-text-muted);
}
[data-purpose='local-session-observation'] :deep(.el-button.is-primary-mono),
.local-cli-workspace :deep(.el-button.local-cli-open) {
  --el-button-bg-color: var(--nx-primary);
  --el-button-border-color: var(--nx-primary);
  --el-button-text-color: var(--nx-on-primary);
  --el-button-hover-bg-color: var(--nx-primary-hover, var(--nx-primary));
  --el-button-hover-border-color: var(--nx-primary-hover, var(--nx-primary));
  --el-button-hover-text-color: var(--nx-on-primary);
}

.wb-local-boundary-note,
.wb-local-error-banner {
  margin: 0;
  padding: 6px 8px;
  border-radius: 7px;
  border: 1px solid var(--nx-border-subtle);
  background: var(--wb-inset-bg);
  color: var(--nx-text-secondary);
  font-size: 10.5px;
  line-height: 1.5;
}
.wb-local-error-banner { border-color: var(--nx-border-hover); color: var(--nx-text-strong); }

[data-purpose='local-session-observation'] .wb-terminal-observed-sessions.is-sessions {
  margin: 0;
  padding: 0;
  border-left: 0;
  display: flex;
  flex-direction: column;
  gap: 6px;
}
[data-purpose='local-session-observation'] .wb-terminal-observed-sessions.is-sessions > li.wb-local-session-card {
  display: flex;
  flex-direction: column;
  align-items: stretch;
  gap: 5px;
  padding: 8px 9px;
  border: 1px solid var(--nx-border);
  border-radius: 9px;
  background: var(--nx-surface-card);
}
[data-purpose='local-session-observation'] .wb-terminal-observed-sessions.is-sessions > li.wb-local-session-card::before {
  display: none;
}
.wb-local-session-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 6px;
  flex-wrap: wrap;
}
.wb-local-session-id-row code {
  display: inline-block;
  max-width: 100%;
  padding: 1px 5px;
  border-radius: 4px;
  background: var(--wb-inset-bg);
  font: 500 10.5px/15px var(--wb-mono);
  color: var(--nx-text-primary);
  overflow-wrap: anywhere;
}
.wb-local-session-cwd {
  display: flex;
  align-items: center;
  gap: 5px;
  padding: 4px 6px;
  border-radius: 6px;
  background: var(--wb-inset-bg);
  min-width: 0;
}
.wb-local-session-cwd code {
  font: 400 10.5px/14px var(--wb-mono);
  color: var(--nx-text-secondary);
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
  min-width: 0;
}
.wb-local-session-actions { display: flex; align-items: center; gap: 6px; padding-top: 2px; }
.local-cli-open { align-self: flex-start; width: auto; min-height: 26px; }
.local-cli-blocker {
  margin: 0;
  font-size: 10.5px;
  line-height: 1.45;
  color: var(--nx-text-secondary);
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 4px 8px;
}
.wb-local-inline-link {
  padding: 0;
  border: 0;
  background: transparent;
  color: var(--nx-text-strong);
  font-size: 10.5px;
  font-weight: 600;
  text-decoration: underline;
  cursor: pointer;
}

/* Collapsible Details ("折叠明细") */
.wb-local-collapsible {
  border-top: 1px solid var(--nx-border-subtle);
  padding-top: 5px;
  margin-top: 2px;
}
.wb-local-collapsible > summary {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 6px;
  list-style: none;
  cursor: pointer;
  font-size: 10.5px;
  line-height: 15px;
  font-weight: 500;
  color: var(--nx-text-muted);
  user-select: none;
}
.wb-local-collapsible > summary::-webkit-details-marker { display: none; }
.wb-local-collapsible > summary:hover { color: var(--nx-text-strong); }
.wb-local-diag-tag {
  font: 400 10px/14px var(--wb-mono);
  color: var(--nx-text-muted);
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}
.wb-local-collapsible-body {
  display: flex;
  flex-direction: column;
  gap: 3px;
  padding-top: 5px;
  font-size: 10.5px;
  line-height: 1.45;
  color: var(--nx-text-muted);
  overflow-wrap: anywhere;
}
.wb-local-collapsible-body p { margin: 0; }
.wb-local-collapsible-body code {
  display: inline-block;
  padding: 1px 4px;
  border-radius: 4px;
  background: var(--wb-inset-bg);
  font: 400 10px/14px var(--wb-mono);
  color: var(--nx-text-secondary);
  overflow-wrap: anywhere;
}

/* Workspace Context Card (Reference Monochrome Divided List) */
[data-workspace-context] .wb-context-list {
  padding: 0;
  gap: 0;
  border: 1px solid var(--nx-border-subtle);
  border-radius: 10px;
  background: var(--nx-surface-card);
  overflow: hidden;
}
[data-workspace-context] .wb-context-row {
  border-radius: 0;
  background: transparent;
  padding: 7px 10px;
}
[data-workspace-context] .wb-context-row + .wb-context-row {
  border-top: 1px solid var(--nx-border-subtle);
}
.wb-context-left { display: inline-flex; align-items: center; gap: 6px; min-width: 0; flex: 1 1 auto; }
.wb-context-icon { width: 14px; height: 14px; flex-shrink: 0; color: var(--nx-text-muted); }
.wb-context-state.is-live { color: var(--nx-text-strong); font-weight: 500; font-variant-numeric: tabular-nums; }

/* Card 3: Remote Terminal — Bounded Header, Long-Text Wrapping, and Pairing Dialog */
[data-terminal-group='remote'] .wb-splice-row { flex-wrap: wrap; gap: 6px; }
[data-terminal-group='remote'] .wb-splice-title-wrap { flex: 1 1 auto; min-width: 0; }
.wb-remote-header-actions {
  display: inline-flex;
  align-items: center;
  gap: 6px;
  flex-shrink: 0;
  margin-left: auto;
}
.wb-remote-pair-btn {
  flex: 0 0 auto;
  height: 22px;
  padding: 0 8px;
  border: 1px solid var(--nx-border-subtle);
  border-radius: 6px;
  background: var(--wb-inset-bg);
  color: var(--nx-text-secondary);
  font-size: 11px;
  line-height: 20px;
  font-weight: 500;
  white-space: nowrap;
  cursor: pointer;
  transition: background-color 120ms ease, border-color 120ms ease, color 120ms ease;
}
.wb-remote-pair-btn:hover {
  color: var(--nx-text-strong);
  border-color: var(--nx-border-hover);
  background: var(--nx-surface-hover);
}
.wb-remote-pills {
  width: 100%;
  min-width: 0;
  max-width: 100%;
  scrollbar-width: none;
  -ms-overflow-style: none;
  padding-bottom: 2px;
}
.wb-remote-pills::-webkit-scrollbar { display: none; width: 0; height: 0; }
.wb-remote-stat { flex: 1 1 auto; min-width: 0; text-align: right; }
.wb-remote-guide { min-width: 0; max-width: 100%; overflow-wrap: anywhere; word-break: break-word; }
.wb-remote-guide-summary {
  display: -webkit-box;
  -webkit-line-clamp: 2;
  -webkit-box-orient: vertical;
  overflow: hidden;
  overflow-wrap: anywhere;
}
.wb-remote-guide .wb-terminal-detail { min-width: 0; }
.wb-remote-guide .wb-terminal-detail-head { flex-wrap: wrap; gap: 4px 8px; min-width: 0; }
.wb-remote-guide .wb-terminal-detail-cmd { flex: 1 1 auto; min-width: 0; }
.wb-remote-state-badge {
  flex-shrink: 0;
  max-width: 100%;
  padding: 1px 6px;
  border-radius: 9999px;
  border: 1px solid var(--nx-border-subtle);
  background: var(--nx-surface-card);
  font-size: 10px;
  line-height: 14px;
  color: var(--nx-text-secondary);
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}
.wb-remote-diag-line {
  display: -webkit-box;
  -webkit-line-clamp: 2;
  -webkit-box-orient: vertical;
  overflow: hidden;
  overflow-wrap: anywhere;
  color: var(--nx-text-secondary);
}
.wb-remote-guide .wb-terminal-events {
  max-height: 120px;
  overflow-y: auto;
  min-width: 0;
  padding-top: 2px;
}
.wb-remote-guide .wb-terminal-ev-line {
  display: -webkit-box;
  -webkit-line-clamp: 2;
  -webkit-box-orient: vertical;
  overflow: hidden;
  overflow-wrap: anywhere;
}
.wb-remote-host-dialog { display: grid; gap: 10px; font-size: 12px; color: var(--nx-text-primary); }
.wb-remote-host-dialog p { margin: 0; line-height: 1.5; color: var(--nx-text-secondary); overflow-wrap: anywhere; }
.wb-remote-host-list { list-style: none; margin: 0; padding: 0; display: grid; gap: 6px; }
.wb-remote-host-list li {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
  padding: 6px 8px;
  border: 1px solid var(--nx-border-subtle);
  border-radius: 8px;
  background: var(--wb-inset-bg);
  min-width: 0;
}
.wb-remote-host-list li span { min-width: 0; overflow-wrap: anywhere; }
.wb-remote-host-dialog form { display: grid; gap: 8px; }
.wb-remote-host-dialog form label { display: grid; gap: 4px; color: var(--nx-text-secondary); }
.wb-remote-host-dialog form label.wb-remote-host-check { display: flex; align-items: flex-start; gap: 6px; }
.wb-remote-host-dialog input:not([type='checkbox']),
.wb-remote-host-dialog select {
  min-width: 0;
  padding: 6px 8px;
  border: 1px solid var(--nx-border);
  border-radius: 6px;
  background: var(--nx-surface-card);
  color: var(--nx-text-primary);
}
.wb-remote-host-dialog button {
  justify-self: start;
  padding: 5px 10px;
  border: 1px solid var(--nx-border);
  border-radius: 6px;
  background: var(--nx-surface-card);
  color: var(--nx-text-primary);
  cursor: pointer;
}

/* Bottom Local Monitor Strip — Monochrome Border & Ellipsis Guard */
.wb-monitor-strip { border: 1px solid var(--nx-border-subtle); }
.wb-monitor-label { flex: 1 1 auto; min-width: 0; }
.wb-monitor-label-text { overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
.wb-monitor-btn { border: 1px solid var(--nx-border-subtle); }


</style>
