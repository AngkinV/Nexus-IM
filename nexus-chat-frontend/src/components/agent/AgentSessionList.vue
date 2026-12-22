<template>
  <aside class="agent-history flex h-full min-h-0 flex-col" :class="{ 'workbench-theme': isWorkbench, 'wb-session-list': isWorkbench }" :aria-label="t('workbench')">
    <template v-if="isWorkbench">
      <!-- Top Search + ⌘K + Collapse + 4 Unified Filter Tabs -->
      <div class="wb-fused-top">
        <div class="wb-search-row">
          <div class="wb-session-search">
            <svg class="wb-search-icon" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.8" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true">
              <circle cx="11" cy="11" r="7" />
              <path d="m20 20-3.5-3.5" />
            </svg>
            <input
              ref="searchInput"
              v-model="searchQuery"
              type="search"
              autocomplete="off"
              aria-keyshortcuts="Meta+K Control+K"
              :placeholder="$t('agent.history.search')"
              :aria-label="t('loadedSearch')"
            />
            <button
              v-if="searchQuery"
              type="button"
              class="wb-search-clear"
              :title="$t('palette.clear')"
              :aria-label="$t('palette.clear')"
              @click="searchQuery = ''; focusSearch()"
            >×</button>
            <kbd v-else class="wb-search-kbd" aria-hidden="true">{{ modifier }}K</kbd>
          </div>
          <button
            v-if="!isMobile"
            type="button"
            class="wb-collapse-btn"
            :title="$t('leftPanel.collapseList')"
            :aria-label="$t('leftPanel.collapseList')"
            @click="toggleList"
          >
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

      <!-- Scrollable Fused Modules: Pulse -> Quire -> Splice -->
      <div class="wb-sidebar-scroll no-scrollbar">
        <!-- MODULE 1: 本轮运行 & 真实热力图 (Pulse: 全部=64格 16x4, 运行=32格 16x2 + 真实步骤与历史只读查看) -->
        <section
          v-show="sectionView === 'all' || sectionView === 'pulse'"
          data-module="pulse"
          class="wb-fused-module"
          :aria-label="t('telemetry')"
        >
          <article class="wb-run-group wb-pulse-surface">
            <div class="wb-pulse-head">
              <span class="wb-pulse-status">
                <span class="wb-pulse-dot" :class="runStatusTone" aria-hidden="true"></span>
                <span>{{ telemetry.isInspectingHistory ? t('historyRunInspect') : t('telemetry') }} · {{ t('state.' + activeRunStatus) }}</span>
              </span>
              <button
                type="button"
                class="wb-pulse-model"
                :title="modelLabel || t('modelUnknown')"
                @click="openAction('providers')"
              >{{ modelLabel || t('modelUnknown') }}</button>
            </div>

            <div class="wb-pulse-latency">
              <span class="wb-pulse-ms">{{ latency != null ? `${latency.toLocaleString()}ms` : t('unwiredShort') }}</span>
              <span class="wb-pulse-sub">{{ latency != null ? t('latestModelCallLatency', { ms: latency.toLocaleString() }) : telemetrySub }}</span>
            </div>

            <!-- Heatmap: 64-slot (16x4) in All tab, 32-slot (16x2) in Run tab — strictly real model.ms -->
            <div v-if="telemetry.hasSamples" class="wb-heatmap-block">
              <div
                class="wb-heatmap-grid"
                :data-heatmap-capacity="telemetry.capacity"
                role="img"
                :aria-label="t('heatmapAria', { count: telemetry.sampleCount, capacity: telemetry.capacity })"
              >
                <span
                  v-for="cell in telemetry.cells"
                  :key="cell.index"
                  class="wb-hm-cell"
                  :class="`is-lvl-${cell.level}`"
                  :title="cell.filled ? `${cell.ms}ms${cell.model ? ' · ' + cell.model : ''}` : ''"
                ></span>
              </div>
              <p class="wb-heatmap-caption">
                {{ telemetry.hasDistribution
                  ? t('heatmapSummary', { count: telemetry.sampleCount, capacity: telemetry.capacity, min: telemetry.minMs, max: telemetry.maxMs })
                  : t('heatmapSingleSample') }}
              </p>
            </div>
            <p v-else class="wb-heatmap-empty" role="status">{{ t('heatmapEmpty') }}</p>

            <div class="wb-pulse-metrics">
              <div class="wb-pulse-metric">
                <span class="wb-metric-label">{{ t('lastInput') }}</span>
                <span class="wb-metric-val">
                  <span>{{ usageDisplayText }}</span>
                  <svg v-if="telemetry.tokenSparkline" class="wb-spark-svg" viewBox="0 0 40 12" fill="none" stroke="currentColor" stroke-width="1.6" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true">
                    <path :d="telemetry.tokenSparkline" />
                  </svg>
                </span>
              </div>
              <div class="wb-pulse-metric is-end">
                <span class="wb-metric-label">{{ t('workspace') }}</span>
                <span class="wb-metric-val">
                  <svg v-if="telemetry.latencySparkline" class="wb-spark-svg" viewBox="0 0 40 12" fill="none" stroke="currentColor" stroke-width="1.6" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true">
                    <path :d="telemetry.latencySparkline" />
                  </svg>
                  <span>{{ t('loadedCount', { n: loadedFiles.length + loadedTasks.length }) }}</span>
                </span>
              </div>
            </div>

            <div v-if="selectedRunKbLabel || kbSources.length" class="wb-pulse-kb">
              <span class="wb-pulse-kb-name">{{ selectedRunKbLabel || $t('agent.knowledge.selectorNone') }}</span>
              <span v-if="kbSources.length" class="wb-pulse-kb-src">{{ t('kbSources', kbSources.length) }}</span>
            </div>
          </article>

          <!-- Run Tab Exclusive Details: Real Execution Steps + Real Session Run History (Read-Only) -->
          <div v-if="sectionView === 'pulse'" data-pulse-detail class="wb-pulse-detail">
            <div v-if="telemetry.isInspectingHistory" class="wb-pulse-readonly-bar" role="status">
              <span>{{ t('inspectingHistoryReadonly') }}</span>
              <button type="button" class="wb-pulse-reset-btn" @click="selectedRunKey = null">{{ t('backToLatestRun') }}</button>
            </div>

            <!-- Real Step Trace Timeline (from selected run's latest real attempt nodes; never fabricated) -->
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
              <p v-else class="wb-sidebar-empty" role="status">
                {{ selectedRun && !selectedRun.hasTrace ? t('noTraceForRun') : t('noStepsYet') }}
              </p>
            </div>

            <!-- Real Run History List (Current Owner + Current Session Only, Read-Only Selection) -->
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
                {{ telemetry.transportFailedCount > 0
                  ? t('transportFailedNoRun', { n: telemetry.transportFailedCount })
                  : telemetry.legacySnapshotCount > 0
                    ? t('legacySnapshotsNoTrace', { n: telemetry.legacySnapshotCount })
                    : t('noRunsRecorded') }}
              </p>
            </div>
          </div>
        </section>

        <!-- MODULE 2: 智能体会话树 (Quire: Sessions View Typography/Spacing + 32px Main AI Blob + Zero Lines/Shadows/Islands) -->
        <section
          v-show="sectionView === 'all' || sectionView === 'quire'"
          data-module="quire"
          data-purpose="bots-section"
          class="wb-fused-module wb-quire-module"
          :class="{ 'is-sessions-focus': sectionView === 'quire' }"
          :aria-label="t('agentSessions')"
        >
          <div class="wb-module-head">
            <span class="wb-module-title">
              <svg class="wb-quire-star" viewBox="0 0 32 32" fill="currentColor" aria-hidden="true">
                <rect x="14.7" y="2" width="2.6" height="9" rx="1.3" />
                <rect x="14.7" y="21" width="2.6" height="9" rx="1.3" />
                <rect x="14.7" y="2" width="2.6" height="9" rx="1.3" transform="rotate(45 16 16)" />
                <rect x="14.7" y="21" width="2.6" height="9" rx="1.3" transform="rotate(45 16 16)" />
                <rect x="14.7" y="2" width="2.6" height="9" rx="1.3" transform="rotate(90 16 16)" />
                <rect x="14.7" y="21" width="2.6" height="9" rx="1.3" transform="rotate(90 16 16)" />
                <rect x="14.7" y="2" width="2.6" height="9" rx="1.3" transform="rotate(135 16 16)" />
                <rect x="14.7" y="21" width="2.6" height="9" rx="1.3" transform="rotate(135 16 16)" />
              </svg>
              <h2>{{ t('agentSessions') }}</h2>
            </span>
            <span class="wb-module-meta">
              <span v-if="agentStore.streaming" class="wb-heading-status live" role="status">
                <span class="wb-live-dot" aria-hidden="true"></span>
                <span>{{ t('oneRunning') }}</span>
              </span>
              <span v-else class="wb-module-count">{{ $t('agent.history.count', { n: agentStore.sessions.length }) }}</span>
              <button
                type="button"
                class="wb-new-session-btn"
                :disabled="newDisabled"
                :aria-label="$t('agent.history.newConversation')"
                :title="`${$t('agent.history.newConversation')} (${modifier}N)`"
                @click="newAgentSession"
              >
                <svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true">
                  <path d="M12 5v14M5 12h14" />
                </svg>
              </button>
            </span>
          </div>

          <div class="wb-agent-tree" :aria-label="t('agentGroupNotice')">
            <!-- Root Display Group: Main AI Entity with 32px Gradient Blob Avatar (not a fake DTO parent) -->
            <div
              v-if="showRootRow"
              class="wb-tree-root"
              :class="{ 'is-selected': Boolean(agentStore.sessionId && agentStore.activeSession), busy: creating || agentStore.switching }"
            >
              <button
                type="button"
                class="wb-tree-root-select"
                :disabled="creating || agentStore.switching"
                :aria-current="agentStore.sessionId && agentStore.activeSession ? 'true' : undefined"
                @click="agentStore.sessionId ? onSelect(agentStore.sessionId) : newAgentSession()"
              >
                <span class="wb-blob-avatar" aria-hidden="true">
                  <svg viewBox="0 0 32 32" fill="none">
                    <path d="M16 3C9.6 3 5.2 7.8 5.2 14.5c0 4.4 1.6 9.2 3.8 11.2 1.2 1.1 2.6-.3 3.8-1.1 1-.7 2-.7 3.2 0 1.2.7 2.2.7 3.2 0 1.2.8 2.6 2.2 3.8 1.1 2.2-2 3.8-6.8 3.8-11.2C26.8 7.8 22.4 3 16 3Z" fill="url(#nxSbActiveGrad)" />
                    <circle cx="12.8" cy="14" class="wb-blob-eye" r="1.5" />
                    <circle cx="19.2" cy="14" class="wb-blob-eye" r="1.5" />
                    <defs>
                      <linearGradient id="nxSbActiveGrad" gradientUnits="userSpaceOnUse" x1="5" x2="27" y1="3" y2="27">
                        <stop stop-color="#f472b6" />
                        <stop offset="0.55" stop-color="#d946ef" />
                        <stop offset="1" stop-color="#9333ea" />
                      </linearGradient>
                    </defs>
                  </svg>
                </span>
                <span class="wb-tree-root-copy">
                  <span class="wb-session-title">
                    <strong>{{ agentStore.activeSession ? titleOf(agentStore.activeSession) : t('defaultAgentRoot') }}</strong>
                    <time v-if="agentStore.activeSession?.updatedAt" :datetime="agentStore.activeSession.updatedAt">{{ formatTime(agentStore.activeSession.updatedAt) }}</time>
                  </span>
                  <span v-if="agentStore.activeSession && activePreview" class="wb-session-preview">{{ activePreview }}</span>
                  <span v-else-if="!agentStore.activeSession" class="wb-session-preview">{{ t('noActiveSessionHint') }}</span>
                </span>
              </button>
              <div v-if="agentStore.activeSession" class="wb-session-row-actions">
                <button type="button" class="wb-row-icon" :disabled="agentStore.switching" :title="$t('agent.history.rename')" :aria-label="$t('agent.history.rename') + ': ' + titleOf(agentStore.activeSession)" @click.stop="onRename(agentStore.activeSession)">
                  <span class="material-symbols-outlined" aria-hidden="true">edit</span>
                </button>
                <button type="button" class="wb-row-icon" :disabled="agentStore.switching" :title="$t('common.delete')" :aria-label="$t('common.delete') + ': ' + titleOf(agentStore.activeSession)" @click.stop="onDelete(agentStore.activeSession)">
                  <span class="material-symbols-outlined" aria-hidden="true">delete</span>
                </button>
              </div>
              <button
                type="button"
                class="wb-tree-toggle"
                :class="{ 'is-collapsed': !effectiveTreeExpanded }"
                :aria-expanded="String(effectiveTreeExpanded)"
                :aria-label="effectiveTreeExpanded ? t('collapseTree') : t('expandTree')"
                :title="effectiveTreeExpanded ? t('collapseTree') : t('expandTree')"
                @click="treeExpanded = !treeExpanded"
              >
                <svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true">
                  <path d="m6 9 6 6 6-6" />
                </svg>
              </button>
            </div>

            <!-- Child Sessions: Single-Line 28px Folder Icon Rows, Never Duplicates Active Session During Search -->
            <ul v-if="listSessions.length && effectiveTreeExpanded" class="wb-tree-children">
              <li v-for="s in listSessions" :key="s.sessionId" :class="{ current: s.sessionId === agentStore.sessionId }">
                <button
                  type="button"
                  class="wb-session-select"
                  :disabled="creating || agentStore.switching"
                  :title="childSessionTooltip(s)"
                  :aria-current="s.sessionId === agentStore.sessionId ? 'true' : undefined"
                  @click="onSelect(s.sessionId)"
                >
                  <span class="wb-session-title">
                    <svg class="wb-folder-icon" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.8" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true">
                      <path d="M3 6a2 2 0 0 1 2-2h5l2 2h7a2 2 0 0 1 2 2v10a2 2 0 0 1-2 2H5a2 2 0 0 1-2-2V6z" />
                    </svg>
                    <strong>{{ titleOf(s) }}</strong>
                    <time v-if="s.updatedAt" :datetime="s.updatedAt">{{ formatTime(s.updatedAt) }}</time>
                  </span>
                  <span v-if="childSessionPreviewText(s)" class="wb-sr-only">{{ childSessionPreviewText(s) }}</span>
                </button>
                <div class="wb-session-row-actions">
                  <button type="button" class="wb-row-icon" :disabled="agentStore.switching" :title="$t('agent.history.rename')" :aria-label="$t('agent.history.rename') + ': ' + titleOf(s)" @click.stop="onRename(s)">
                    <span class="material-symbols-outlined" aria-hidden="true">edit</span>
                  </button>
                  <button type="button" class="wb-row-icon" :disabled="agentStore.switching" :title="$t('common.delete')" :aria-label="$t('common.delete') + ': ' + titleOf(s)" @click.stop="onDelete(s)">
                    <span class="material-symbols-outlined" aria-hidden="true">delete</span>
                  </button>
                </div>
              </li>
            </ul>

            <p v-if="showSessionEmptyState" class="wb-sidebar-empty" role="status">
              {{ agentStore.sessionsLoading ? $t('common.loading') : hasSearchQuery ? $t('agent.history.noMatch') : $t('agent.history.empty') }}
            </p>
          </div>
        </section>

        <!-- MODULE 3: 工作区与外部终端 (Splice: Workspace View Exclusive Details + Dynamic Location-Based Terminals) -->
        <section
          v-show="sectionView === 'all' || sectionView === 'splice'"
          data-module="splice"
          data-purpose="terminals-section"
          class="wb-fused-module wb-splice-module"
          :aria-label="t('workspaceAndTerminals')"
        >
          <div class="wb-module-head">
            <h2>{{ t('workspaceAndTerminals') }}</h2>
            <span class="wb-online-badge" :class="{ 'is-online': terminalStore.onlineCount > 0 }">
              <span class="wb-online-dot" aria-hidden="true"></span>
              <span>{{ t('onlineCount', { n: terminalStore.onlineCount }) }}</span>
            </span>
          </div>

          <!-- Block 1: 会话工作区 (Real task progress bar when tasks > 0, never fake 100%, collapsible real files/tasks) -->
          <article class="wb-splice-block">
            <div class="wb-splice-row">
              <span class="wb-splice-title-wrap">
                <h3>{{ t('workspace') }}</h3>
                <span v-if="loadedTasks.length > 0" class="wb-online-dot is-online" aria-hidden="true"></span>
              </span>
              <button
                type="button"
                role="switch"
                class="wb-switch"
                :class="{ 'is-on': workspaceExpanded }"
                :aria-checked="String(workspaceExpanded)"
                :aria-label="t('toggleWorkspace')"
                @click="toggleWorkspaceSection"
              >
                <span class="wb-switch-thumb" aria-hidden="true"></span>
              </button>
            </div>
            <div class="wb-splice-foot">
              <div class="wb-splice-icons">
                <button
                  type="button"
                  class="wb-splice-icon-btn is-terracotta"
                  :disabled="!agentStore.sessionId"
                  :title="`${t('files')} (${loadedFiles.length})`"
                  :aria-label="t('files')"
                  @click="openAction('files')"
                >
                  <svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.8" stroke-linecap="round" aria-hidden="true">
                    <path d="M12 2v20M2 12h20M4.9 4.9l14.2 14.2M19.1 4.9 4.9 19.1" />
                  </svg>
                </button>
                <span class="wb-splice-sep" aria-hidden="true">›</span>
                <button
                  type="button"
                  class="wb-splice-icon-btn"
                  :disabled="!agentStore.sessionId"
                  :title="`${t('tasks')} (${completedTasks}/${loadedTasks.length})`"
                  :aria-label="t('tasks')"
                  @click="openAction('tasks')"
                >
                  <svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.8" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true">
                    <circle cx="12" cy="12" r="9" />
                    <path d="m9 12 2 2 4-4" />
                  </svg>
                </button>
              </div>
              <button
                type="button"
                class="wb-splice-summary-btn"
                :aria-expanded="String(workspaceExpanded)"
                @click="toggleWorkspaceSection"
              >
                <span class="wb-splice-stat">{{ t('workspaceSummary', { files: loadedFiles.length, done: completedTasks, total: loadedTasks.length }) }}</span>
              </button>
            </div>

            <!-- Real Task Progress Bar: strictly completedTasks / loadedTasks (empty tasks -> 0% / no fake 100%) -->
            <div
              v-if="sectionView === 'splice' || loadedTasks.length > 0"
              class="wb-progress-track"
              role="progressbar"
              :aria-valuenow="taskProgressPct"
              aria-valuemin="0"
              aria-valuemax="100"
              :aria-label="loadedTasks.length > 0 ? t('taskProgressAria', { pct: taskProgressPct }) : t('taskProgressEmpty')"
            >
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
            </div>
          </article>

          <!-- Block 2: 本机外部终端 (Dynamic count by Java location === 'local', horizontal scroll switcher) -->
          <article class="wb-splice-block" data-terminal-group="local">
            <div class="wb-splice-row">
              <span class="wb-splice-title-wrap">
                <h3>{{ t('localExternalTerminals') }}</h3>
                <span v-if="terminalStore.localTargets.length" class="wb-count-pill">{{ t('targetCount', { n: terminalStore.localTargets.length }) }}</span>
              </span>
              <button
                type="button"
                role="switch"
                class="wb-switch"
                :class="{ 'is-on': terminalStore.localConnected }"
                :aria-checked="String(terminalStore.localConnected)"
                :aria-label="t('enableLocalObserve')"
                :disabled="terminalStore.loading"
                @click="onToggleLocalTerminals"
              >
                <span class="wb-switch-thumb" aria-hidden="true"></span>
              </button>
            </div>

            <!-- Dynamic Horizontal Scroll Strip for Local Targets -->
            <div
              v-if="terminalStore.localTargets.length"
              class="wb-term-pills no-scrollbar"
              role="tablist"
              :aria-label="t('localExternalTerminals')"
            >
              <button
                v-for="target in terminalStore.localTargets"
                :key="target.targetId"
                type="button"
                role="tab"
                class="wb-term-pill"
                :class="{ 'is-active': terminalStore.selectedTargetId === target.targetId }"
                :aria-selected="String(terminalStore.selectedTargetId === target.targetId)"
                @click="onSelectTerminalTarget(target, 'local')"
              >
                <span class="wb-term-pill-name">{{ targetDisplayName(target) }}</span>
                <span class="wb-online-dot" :class="terminalDotClass(target)" aria-hidden="true"></span>
                <span class="wb-term-pill-meta">{{ targetStateLabel(target) }}</span>
              </button>
            </div>

            <div class="wb-splice-foot">
              <div class="wb-splice-icons">
                <span class="wb-splice-icon-chip is-indigo" aria-hidden="true">
                  <svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round">
                    <path d="m4 17 6-6-6-6M12 19h8" />
                  </svg>
                </span>
              </div>
              <span class="wb-splice-stat">{{ localTerminalStatusText }}</span>
            </div>

            <div v-if="terminalGuide === 'local' || (selectedLocalTarget && sectionView === 'splice')" class="wb-terminal-guide" role="status">
              <p>{{ localGuideText }}</p>
              <div v-if="selectedLocalTarget" class="wb-terminal-detail">
                <div class="wb-terminal-detail-head">
                  <span class="wb-terminal-detail-cmd">{{ targetMetaLine(selectedLocalTarget) }}</span>
                  <span>{{ targetStateLabel(selectedLocalTarget) }}</span>
                </div>
                <p v-if="selectedLocalTarget.unsupportedReason && selectedLocalTarget.unsupportedReason !== localGuideText">{{ selectedLocalTarget.unsupportedReason }}</p>
                <div v-if="terminalStore.selectedTargetId === selectedLocalTarget.targetId" class="wb-terminal-events">
                  <p v-if="terminalStore.eventsLoading">{{ t('checking') }}</p>
                  <p v-else-if="terminalStore.eventsError">{{ terminalStore.eventsError }}</p>
                  <p v-else-if="terminalStore.eventsGap">{{ t('terminalHistoryGap') }}</p>
                  <p v-for="ev in terminalStore.targetEvents.slice(-5)" :key="`${ev.cursor}:${ev.sequence}`" class="wb-terminal-ev-line">
                    <span>{{ ev.type }}</span>
                    <span v-if="ev.text"> · {{ ev.text }}</span>
                  </p>
                </div>
              </div>
            </div>

            <div class="wb-terminal-guide" data-purpose="local-session-observation">
              <div class="wb-splice-row">
                <strong>{{ t('localSessionObservation') }}</strong>
                <span>{{ t('localSetupState', { state: terminalStore.localSetup.status }) }}</span>
              </div>
              <div class="wb-splice-icons" role="group" :aria-label="t('localProductSelection')">
                <label v-for="product in localObservationProducts" :key="product.id" class="wb-splice-stat">
                  <input type="checkbox" :value="product.id" v-model="selectedLocalObservationProducts" :disabled="terminalStore.localSetupBusy">
                  {{ t(product.label) }}
                </label>
              </div>
              <div class="wb-splice-icons">
                <button type="button" class="wb-mini-icon" :disabled="terminalStore.localSetupBusy" @click="checkLocalObservation">{{ t('checkLocalObservation') }}</button>
                <button type="button" class="wb-mini-icon" :disabled="!canEnableLocalObservation || terminalStore.localSetupBusy" @click="enableLocalObservation">{{ t('enableLocalObservation') }}</button>
                <button type="button" class="wb-mini-icon" :disabled="!canRevokeLocalObservation || terminalStore.localSetupBusy" @click="confirmRevokeLocalObservation">{{ t('revokeLocalObservation') }}</button>
              </div>
              <p role="status">{{ t('localDiscoveryState', { state: terminalStore.localDiscovery.status }) }}</p>
              <p v-if="terminalStore.localDiscovery.observationErrors?.length" role="status">{{ t('localObservationErrors', { count: terminalStore.localDiscovery.observationErrors.length }) }}</p>
              <ul v-if="terminalStore.localProcesses.length" class="wb-terminal-observed-sessions is-processes">
                <li v-for="process in terminalStore.localProcesses" :key="process.id">
                  <strong>{{ localProductName(process.agentKind) }}</strong>
                  <span>{{ process.processAlive ? t('processOnline') : t('processOffline') }}</span>
                </li>
              </ul>
              <ul v-if="terminalStore.localSessions.length" class="wb-terminal-observed-sessions is-sessions">
                <li v-for="session in terminalStore.localSessions" :key="`${session.id}:${session.instanceId}:${session.lifecycleGeneration}`">
                  <strong>{{ localProductName(session.agentKind) }}</strong>
                  <span>{{ t('observedSessionState.' + session.lifecycle) }}</span>
                  <code v-if="session.sessionId">{{ session.sessionId }}</code>
                  <span v-if="session.agentKind === 'pi-cli'">{{ t('observedTaskState.' + session.taskState) }}</span>
                </li>
              </ul>
              <p v-else class="wb-sidebar-empty">{{ t('noObservedSessions') }}</p>
            </div>
          </article>

          <!-- Block 3: 远程终端 (Dynamic count by Java location === 'remote', horizontal scroll switcher) -->
          <article class="wb-splice-block" data-terminal-group="remote">
            <div class="wb-splice-row">
              <span class="wb-splice-title-wrap">
                <h3>{{ t('remoteTerminal') }}</h3>
                <span v-if="terminalStore.remoteTargets.length" class="wb-count-pill">{{ t('targetCount', { n: terminalStore.remoteTargets.length }) }}</span>
              </span>
              <button type="button" class="wb-mini-icon" @click="openRemoteHostDialog">{{ t('pairRemoteHost') }}</button>
              <button
                type="button"
                role="switch"
                class="wb-switch"
                :class="{ 'is-on': terminalStore.remoteConnected }"
                :aria-checked="String(terminalStore.remoteConnected)"
                :aria-label="t('enableRemoteTerminal')"
                :disabled="terminalStore.loading"
                @click="onToggleRemoteTerminals"
              >
                <span class="wb-switch-thumb" aria-hidden="true"></span>
              </button>
            </div>

            <!-- Dynamic Horizontal Scroll Strip for Remote Targets -->
            <div
              v-if="terminalStore.remoteTargets.length"
              class="wb-term-pills no-scrollbar"
              role="tablist"
              :aria-label="t('remoteTerminal')"
            >
              <button
                v-for="target in terminalStore.remoteTargets"
                :key="target.targetId"
                type="button"
                role="tab"
                class="wb-term-pill"
                :class="{ 'is-active': terminalStore.selectedTargetId === target.targetId }"
                :aria-selected="String(terminalStore.selectedTargetId === target.targetId)"
                @click="onSelectTerminalTarget(target, 'remote')"
              >
                <span class="wb-term-pill-name">{{ targetDisplayName(target) }}</span>
                <span class="wb-online-dot" :class="terminalDotClass(target)" aria-hidden="true"></span>
                <span class="wb-term-pill-meta">{{ targetStateLabel(target) }}</span>
              </button>
            </div>

            <div class="wb-splice-foot">
              <div class="wb-splice-icons">
                <span class="wb-splice-icon-chip is-sky" aria-hidden="true">
                  <svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.8" stroke-linecap="round" stroke-linejoin="round">
                    <rect x="2" y="3" width="20" height="14" rx="2" />
                    <path d="M8 21h8M12 17v4" />
                  </svg>
                </span>
              </div>
              <span class="wb-splice-stat">{{ remoteStatusText }}</span>
            </div>

            <div v-if="terminalGuide === 'remote' || (selectedRemoteTarget && sectionView === 'splice')" class="wb-terminal-guide" role="status">
              <p>{{ remoteGuideText }}</p>
              <div v-if="selectedRemoteTarget" class="wb-terminal-detail">
                <div class="wb-terminal-detail-head">
                  <span class="wb-terminal-detail-cmd">{{ targetMetaLine(selectedRemoteTarget) }}</span>
                  <span>{{ targetStateLabel(selectedRemoteTarget) }}</span>
                </div>
                <p v-if="selectedRemoteTarget.unsupportedReason && selectedRemoteTarget.unsupportedReason !== remoteGuideText">{{ selectedRemoteTarget.unsupportedReason }}</p>
                <div v-if="terminalStore.selectedTargetId === selectedRemoteTarget.targetId" class="wb-terminal-events">
                  <p v-if="terminalStore.eventsLoading">{{ t('checking') }}</p>
                  <p v-else-if="terminalStore.eventsError">{{ terminalStore.eventsError }}</p>
                  <p v-else-if="terminalStore.eventsGap">{{ t('terminalHistoryGap') }}</p>
                  <p v-for="ev in terminalStore.targetEvents.slice(-5)" :key="`${ev.cursor}:${ev.sequence}`" class="wb-terminal-ev-line">
                    <span>{{ ev.type }}</span>
                    <span v-if="ev.text"> · {{ ev.text }}</span>
                  </p>
                </div>
              </div>
            </div>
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
                <label><input v-model="remoteHostConfirmed" type="checkbox" required> {{ t('confirmRemoteHostRegistration') }}</label>
                <button type="submit" :disabled="remoteHostBusy || !remoteHostConfirmed || !remoteHostId">{{ t('pairRemoteHost') }}</button>
              </form>
              <p v-if="remoteHostError" role="alert">{{ remoteHostError }}</p>
            </div>
          </el-dialog>

          <!-- Workspace Tab Exclusive Context Block: Real Authorized Scope / KB / Session Files (Zero Fake Directories) -->
          <div v-if="sectionView === 'splice'" data-workspace-context class="wb-pulse-section">
            <div class="wb-module-head">
              <h2>{{ t('workspaceContext') }}</h2>
              <button
                type="button"
                class="wb-context-action-btn"
                :disabled="!agentStore.sessionId"
                @click="openAction('files')"
              >{{ t('manageFiles') }}</button>
            </div>
            <div class="wb-context-list">
              <div class="wb-context-row">
                <span class="wb-context-name">{{ t('authorizedScope') }}</span>
                <span class="wb-context-state">{{ scopeSummaryText }}</span>
              </div>
              <div class="wb-context-row">
                <span class="wb-context-name">{{ workspaceKbLabel || $t('agent.knowledge.selectorNone') }}</span>
                <span class="wb-context-state">{{ t('knowledge') }}</span>
              </div>
              <div v-for="file in loadedFiles.slice(0, 4)" :key="file.id" class="wb-context-row">
                <span class="wb-context-name wb-mono-text">{{ file.fileName }}</span>
                <span class="wb-context-state">{{ t('loadedFile') }}</span>
              </div>
            </div>
          </div>
        </section>
      </div>

      <!-- Bottom Compact Local Terminal Process Strip (Strictly Neutral Bars Without Real Process Samples) -->
      <div class="wb-monitor-strip-wrap">
        <div class="wb-monitor-strip">
          <div class="wb-monitor-label">
            <span class="wb-online-dot" :class="{ 'is-online': terminalStore.localMonitorActive }" aria-hidden="true"></span>
            <span>{{ t('localProcessStrip') }}</span>
          </div>
          <div
            class="wb-activity-bars"
            :data-has-process-samples="String(telemetry.hasProcessSamples)"
            :aria-label="telemetry.hasProcessSamples ? t('processActivity') : t('processUnmonitored')"
            :title="telemetry.hasProcessSamples ? t('processActivity') : t('processUnmonitored')"
          >
            <span
              v-for="bar in telemetry.activityBars"
              :key="bar.index"
              class="wb-act-bar"
              :class="`is-${bar.tone}`"
              :style="{ height: `${bar.heightPct}%` }"
            ></span>
          </div>
          <button
            type="button"
            class="wb-monitor-btn"
            :disabled="terminalStore.loading"
            @click="onCheckMonitor"
          >{{ monitorButtonText }}</button>
        </div>
      </div>

      <!-- Bottom Scrollable Utility & Live Terminal CLI Dock (No Scrollbar) -->
      <footer class="wb-sidebar-tools no-scrollbar" data-purpose="sidebar-footer" :aria-label="t('tools')">
        <div class="wb-dock-track">
          <!-- 1. 应用/MCP 模块网格 -->
          <button type="button" class="wb-foot-btn" :title="t('mcp')" :aria-label="t('mcp')" @click="openAction('mcp')">
            <svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.8" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true">
              <rect x="3" y="3" width="7" height="7" rx="1.5" />
              <rect x="14" y="3" width="7" height="7" rx="1.5" />
              <rect x="3" y="14" width="7" height="7" rx="1.5" />
              <rect x="14" y="14" width="7" height="7" rx="1.5" />
            </svg>
            <span v-if="enabledMcpCount" class="wb-foot-badge">{{ enabledMcpCount }}</span>
          </button>

          <!-- 2. 参数调节 -->
          <button type="button" class="wb-foot-btn" :title="t('tune')" :aria-label="t('tune')" @click="openAction('tune')">
            <svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.8" stroke-linecap="round" aria-hidden="true">
              <path d="M4 6h16M4 12h16M4 18h16" />
              <circle cx="9" cy="6" r="2" fill="currentColor" />
              <circle cx="15" cy="12" r="2" fill="currentColor" />
              <circle cx="10" cy="18" r="2" fill="currentColor" />
            </svg>
          </button>

          <!-- 3. 系统/模型设置 -->
          <button type="button" class="wb-foot-btn" :title="t('providers')" :aria-label="t('providers')" @click="openAction('providers')">
            <svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.8" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true">
              <circle cx="12" cy="12" r="3" />
              <path d="M19.4 15a1.65 1.65 0 0 0 .33 1.82l.06.06a2 2 0 1 1-2.83 2.83l-.06-.06a1.65 1.65 0 0 0-1.82-.33 1.65 1.65 0 0 0-1 1.51V21a2 2 0 0 1-4 0v-.09A1.65 1.65 0 0 0 9 19.4a1.65 1.65 0 0 0-1.82.33l-.06.06a2 2 0 1 1-2.83-2.83l.06-.06a1.65 1.65 0 0 0 .33-1.82 1.65 1.65 0 0 0-1.51-1H3a2 2 0 0 1 0-4h.09A1.65 1.65 0 0 0 4.6 9a1.65 1.65 0 0 0-.33-1.82l-.06-.06a2 2 0 1 1 2.83-2.83l.06.06a1.65 1.65 0 0 0 1.82.33H9a1.65 1.65 0 0 0 1-1.51V3a2 2 0 0 1 4 0v.09a1.65 1.65 0 0 0 1 1.51 1.65 1.65 0 0 0 1.82-.33l.06-.06a2 2 0 1 1 2.83 2.83l-.06.06a1.65 1.65 0 0 0-.33 1.82V9c.26.6.84 1 1.51 1H21a2 2 0 0 1 0 4h-.09c-.67 0-1.25.4-1.51 1z" />
            </svg>
          </button>

          <!-- 4. 文档与知识库 (Highlighted Tonal Pill) -->
          <button type="button" class="wb-foot-btn is-knowledge" :title="t('knowledge')" :aria-label="t('knowledge')" @click="openAction('knowledge')">
            <svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.8" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true">
              <path d="M2 3h6a4 4 0 0 1 4 4v14a3 3 0 0 0-3-3H2z" />
              <path d="M22 3h-6a4 4 0 0 0-4 4v14a3 3 0 0 1 3-3h7z" />
            </svg>
          </button>

          <!-- 5. 会话记忆 -->
          <button type="button" class="wb-foot-btn is-amber" :disabled="!agentStore.sessionId" :title="t('memory')" :aria-label="t('memory')" @click="openAction('memory')">
            <svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" aria-hidden="true">
              <path d="M12 2v20M2 12h20M4.9 4.9l14.2 14.2M19.1 4.9 4.9 19.1" />
            </svg>
          </button>

          <!-- 6. 产物 (Real artifactCount badge) -->
          <button type="button" class="wb-foot-btn is-sky" :disabled="!agentStore.sessionId || !artifactCount" :title="`${t('artifacts')} (${artifactCount})`" :aria-label="t('artifacts')" @click="openAction('artifacts')">
            <svg viewBox="0 0 24 24" fill="currentColor" aria-hidden="true">
              <path d="M12 2L14.6 9.4L22 12L14.6 14.6L12 22L9.4 14.6L2 12L9.4 9.4L12 2Z" />
            </svg>
            <span v-if="artifactCount" class="wb-foot-badge">{{ artifactCount }}</span>
          </button>

          <!-- 7. 外部终端 CLI 状态入口 (Real connected count only, zero fabricated CLI counts) -->
          <button
            v-if="!terminalStore.groupedOnlineCli.length"
            type="button"
            class="wb-foot-btn is-indigo"
            :title="terminalDockTitle"
            :aria-label="terminalDockTitle"
            @click="onOpenTerminalDock"
          >
            <svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true">
              <path d="m4 17 6-6-6-6M12 19h8" />
            </svg>
          </button>
          <button
            v-for="group in terminalStore.groupedOnlineCli"
            :key="group.kind"
            type="button"
            class="wb-foot-btn is-indigo"
            :title="`${group.kind} (${group.targets.length})`"
            :aria-label="`${group.kind} (${group.targets.length})`"
            @click="onOpenTerminalDock"
          >
            <svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true">
              <path d="m4 17 6-6-6-6M12 19h8" />
            </svg>
            <span v-if="group.targets.length > 1" class="wb-foot-badge">{{ group.targets.length }}</span>
          </button>
        </div>
      </footer>
    </template>
  </aside>
</template>

<script setup>
import { computed, inject, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import { useI18n } from 'vue-i18n'
import { ElMessage, ElMessageBox } from 'element-plus'
import dayjs from 'dayjs'
import { useAgentStore } from '@/stores/agent'
import { useSettingsStore } from '@/stores/settings'
import { useKnowledgeStore } from '@/stores/knowledge'
import { useAgentWorkspaceStore } from '@/stores/agentWorkspace'
import { useExternalTerminalStore } from '@/stores/externalTerminal'
import { LEGACY_LOCAL_OBSERVATION_PRODUCT_IDS, LOCAL_OBSERVATION_PRODUCT_IDS, enabledLocalObservationProducts } from '@/services/terminalApi'
import { useUserStore } from '@/stores/user'
import {
  HEATMAP_CAPACITY_FUSED,
  HEATMAP_CAPACITY_RUN,
  collectWorkbenchTelemetry
} from './workbenchTelemetry.js'

const { t: globalT } = useI18n({ useScope: 'global' })
const { t } = useI18n({ messages: {
  en: {
    workbench: 'AI workbench', moduleFilter: 'Module filter',
    tab: { all: 'All', pulse: 'Runs', quire: 'Sessions', splice: 'Workspace' },
    modelUnknown: 'Model not reported', latestModelCallLatency: 'Latest model call: {ms} ms', lastCompletedCall: 'Last completed: {model} · {ms} ms', kbSources: '{n} KB source | {n} KB sources',
    agentSessions: 'Agent sessions', agentGroupNotice: 'AI assistant display group',
    defaultAgentRoot: 'AI Assistant · No active session', noActiveSessionHint: 'Click to create a new conversation', oneRunning: '1 running',
    collapseTree: 'Collapse session tree', expandTree: 'Expand session tree',
    workspaceAndTerminals: 'Workspace & External Terminals', onlineCount: 'Online {n}', targetCount: '{n}',
    workspace: 'Session workspace', toggleWorkspace: 'Toggle session workspace details',
    workspaceSummary: '{files} files · {done}/{total} tasks',
    taskProgressAria: 'Task completion {pct}%', taskProgressEmpty: 'No tasks recorded',
    workspaceContext: 'Workspace context', manageFiles: 'Files', authorizedScope: 'Authorized scope',
    scopePrivateOnly: 'Private only', scopeTargetsCount: '{n} target(s)',
    loadedCount: '{n} loaded', unwiredShort: '—', notReported: 'Not reported', lastInput: 'Last input', partialSuffix: ' (partial)', priorReceiptIncomplete: 'Prior receipt {tokens} (incomplete)',
    heatmapAria: 'Model latency distribution: {count} of {capacity} samples',
    heatmapSummary: '{count}/{capacity} model samples · {min}–{max}ms',
    heatmapSingleSample: '1 model sample recorded; run more turns to build a distribution.',
    heatmapEmpty: 'No model latency samples yet. Send a turn to plot real response times.',
    runSteps: 'Execution steps', stepCount: '{n} steps', reusedTag: 'Reused',
    noTraceForRun: 'No step trace recorded for this run.', noStepsYet: 'No execution steps recorded in this session yet.',
    recentRuns: 'Recent runs', recordedRunsCount: '{n} runs recorded in session',
    noRunsRecorded: 'No runs recorded in the current session yet.',
    transportFailedNoRun: '{n} failed request(s) with no confirmed backend run; not counted among recorded runs.',
    legacySnapshotsNoTrace: '{n} legacy snapshot message(s) without trace are not fabricated as runs.',
    historyRunInspect: 'Selected run (read-only)', inspectingHistoryReadonly: 'Viewing historical run (read-only; live session unchanged)', backToLatestRun: 'Latest',
    localExternalTerminals: 'Local External Terminals', remoteTerminal: 'Remote Terminal',
    enableLocalObserve: 'Check local external terminal status', enableRemoteTerminal: 'Check remote terminal connection',
    localProcessStrip: 'Local terminal processes', processActivity: 'Process activity', processUnmonitored: 'No local process samples (not monitored)',
    enableMonitor: 'Check status', monitorActive: 'Connected', checking: 'Checking…',
    localSessionObservation: 'Local session observation', localProductSelection: 'Local observation products', localProductClaude: 'Claude Code', localProductPi: 'Pi CLI', localProductCodex: 'Codex',
    localSetupState: 'Setup: {state}', localDiscoveryState: 'Discovery: {state}', localObservationErrors: '{count} observation record(s) rejected.',
    processOnline: 'Process online', processOffline: 'Process not running', checkLocalObservation: 'Check', enableLocalObservation: 'Enable observation', revokeLocalObservation: 'Revoke observation',
    noObservedSessions: 'No locally observed sessions. Process and session observation is metadata-only and requires native consent.',
    observedSessionState: { live: 'Live process', ended: 'Ended', unmatched: 'Process unverified' },
    observedTaskState: { idle: 'Idle', running: 'Running', aborted: 'Aborted', ended: 'Ended', unknown: 'Unknown' },
    confirmRevokeLocalObservation: 'Revoke local observation for the selected products?',
    pairRemoteHost: 'Pair remote host', revokeRemoteHost: 'Revoke remote host', remoteHostId: 'Configured host ID', remoteHostName: 'Display name',
    confirmRemoteHostRegistration: 'I confirm this remote host is configured for my account.', remotePairingBoundary: 'Pairing only registers a host already configured for this account; it does not start a connector or create a terminal session.',
    remoteHostsNone: 'No unregistered remote host is available for pairing.', remoteHostRegistered: 'Host registration completed.',
    localObserverNotConnected: 'Local connector not connected', claudeUnsupported: 'Attach control unsupported',
    remoteDisconnected: 'Remote node not connected', terminalServiceDisabled: 'Terminal service disabled',
    terminalUnauthorized: 'Authorization required', terminalUnavailable: 'Status unavailable', connectedTargetsCount: '{n} connected',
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
    tasks: 'Tasks', files: 'Files', loadedSearch: 'Search loaded sessions, messages, tasks and files',
    listView: 'List view', gridView: 'Grid view', filter: 'Task status',
    taskState: { all: 'All', pending: 'Pending', done: 'Done', unknown: 'Not reported' },
    noTasks: 'No loaded tasks match this view.', noFiles: 'No loaded files match this search.', loadedFile: 'Loaded session file',
    telemetry: 'Current run', tools: 'Workbench tools and terminal CLI dock',
    mcp: 'MCP services', tune: 'Tune request', providers: 'Model settings', knowledge: 'Knowledge bases',
    memory: 'Session memory', artifacts: 'Artifacts', terminalDock: 'External terminal CLI status',
    actionUnavailable: 'This entry is not available in the current view.',
    state: { unknown: 'Not reported', waiting_tool: 'Waiting for tool', waiting_approval: 'Waiting for approval', stop_requested: 'Stop unconfirmed', partial: 'Partially completed', idle: 'Idle', queued: 'Queued', running: 'Running', done: 'Completed', interrupted: 'Interrupted', cancelled: 'Cancelled', error: 'Failed', limited: 'Limit reached', skipped: 'Skipped' },
    phase: { context: 'Context', knowledge: 'Knowledge', web_search: 'Web search', attachments: 'Attachments', model: 'Model call', tool: 'Tool call', tools: 'Tools', collaboration: 'Collaboration', validate_output: 'Output validation', mock: 'Mock' }
  },
  zh: {
    workbench: 'AI 工作台', moduleFilter: '模块筛选',
    tab: { all: '全部', pulse: '运行', quire: '会话', splice: '工作区' },
    modelUnknown: '模型未报告', latestModelCallLatency: '最近模型调用 {ms} 毫秒', lastCompletedCall: '最近完成：{model} · {ms}ms', kbSources: '{n} 个知识库来源',
    agentSessions: '智能体会话', agentGroupNotice: 'AI 实体展示组',
    defaultAgentRoot: 'AI 助手 · 暂无当前会话', noActiveSessionHint: '点击新建会话', oneRunning: '1 运行中',
    collapseTree: '折叠会话树', expandTree: '展开会话树',
    workspaceAndTerminals: '工作区与外部终端', onlineCount: '在线 {n}', targetCount: '{n} 个',
    workspace: '会话工作区', toggleWorkspace: '展开或收起会话工作区明细',
    workspaceSummary: '{files} 文件 · {done}/{total} 任务',
    taskProgressAria: '任务完成进度 {pct}%', taskProgressEmpty: '暂无任务进度',
    workspaceContext: '工作区与授权上下文', manageFiles: '管理文件', authorizedScope: '读取授权范围',
    scopePrivateOnly: '仅私有对话', scopeTargetsCount: '{n} 个已授权目标',
    loadedCount: '{n} 项已加载', unwiredShort: '—', notReported: '未上报', lastInput: '本轮输入', partialSuffix: '（部分）', priorReceiptIncomplete: '截至旧回执 {tokens}（未完成）',
    heatmapAria: '模型响应耗时分布：已采集 {count}/{capacity} 次样本',
    heatmapSummary: '已采集 {count}/{capacity} 次模型调用 · {min}–{max}ms',
    heatmapSingleSample: '已采集 1 条真实耗时样本，更多调用后形成分布。',
    heatmapEmpty: '暂无真实模型耗时样本，发起对话后按实际耗时渲染分布。',
    runSteps: '本轮执行步骤', stepCount: '{n} 步', reusedTag: '复用',
    noTraceForRun: '该轮记录未提供步骤 trace，不虚构执行步骤。', noStepsYet: '当前会话尚无已上报的执行步骤。',
    recentRuns: '近期运行记录', recordedRunsCount: '本会话已记录 {n} 轮',
    noRunsRecorded: '当前会话尚无已记录的真实运行轮次。',
    transportFailedNoRun: '存在 {n} 次请求传输失败且未确认后台运行（未计入已记录运行轮次）。',
    legacySnapshotsNoTrace: '已有 {n} 条无 trace 旧快照记录（未提供运行轨迹，不造 run）。',
    historyRunInspect: '历史运行（只读）', inspectingHistoryReadonly: '只读查看历史运行，不影响当前会话与输入', backToLatestRun: '返回最新',
    localExternalTerminals: '本机外部终端', remoteTerminal: '远程终端',
    enableLocalObserve: '检查本机外部终端连接状态', enableRemoteTerminal: '检查远程终端连接状态',
    localProcessStrip: '本机终端进程', processActivity: '进程活跃度', processUnmonitored: '未监控（无真实进程采样）',
    enableMonitor: '检查状态', monitorActive: '已连接', checking: '检查中…',
    localSessionObservation: '本机会话观察', localProductSelection: '本机观察产品', localProductClaude: 'Claude Code', localProductPi: 'Pi CLI', localProductCodex: 'Codex',
    localSetupState: '设置：{state}', localDiscoveryState: '发现状态：{state}', localObservationErrors: '已拒收 {count} 条观察记录。',
    processOnline: '进程在线', processOffline: '进程未运行', checkLocalObservation: '检查', enableLocalObservation: '启用观察', revokeLocalObservation: '撤销观察',
    noObservedSessions: '暂无本机观察会话。进程与会话观察仅传递 metadata，并需原生授权。',
    observedSessionState: { live: '进程在线', ended: '已结束', unmatched: '进程未确认' },
    observedTaskState: { idle: '空闲', running: '运行中', aborted: '已中止', ended: '已结束', unknown: '未知' },
    confirmRevokeLocalObservation: '撤销所选产品的本机观察？',
    pairRemoteHost: '配对远程主机', revokeRemoteHost: '撤销远程主机', remoteHostId: '已配置主机 ID', remoteHostName: '显示名称',
    confirmRemoteHostRegistration: '我确认该远程主机已为当前账号配置。', remotePairingBoundary: '配对仅登记已为当前账号配置的主机；不会启动连接器或创建终端会话。',
    remoteHostsNone: '没有可配对的未登记远程主机。', remoteHostRegistered: '主机登记已完成。',
    localObserverNotConnected: '本机观察组件未连接', claudeUnsupported: '不支持 attach 控制面',
    remoteDisconnected: '远程节点未连接', terminalServiceDisabled: '终端服务未启用',
    terminalUnauthorized: '鉴权失败或未登录', terminalUnavailable: '状态读取失败', connectedTargetsCount: '已连接 {n} 项',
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
    tasks: '任务', files: '文件', loadedSearch: '搜索已加载的会话、消息、任务与文件',
    listView: '列表视图', gridView: '网格视图', filter: '任务状态',
    taskState: { all: '全部', pending: '待完成', done: '已完成', unknown: '状态未上报' },
    noTasks: '当前筛选没有已加载任务。', noFiles: '当前搜索没有已加载文件。', loadedFile: '已加载会话文件',
    telemetry: '本轮运行', tools: '底部快捷与外部终端 CLI',
    mcp: 'MCP 服务', tune: '参数调优', providers: '模型设置', knowledge: '知识库管理',
    memory: '会话记忆', artifacts: '产物', terminalDock: '外部终端 CLI 状态',
    actionUnavailable: '当前视图无法打开此入口。',
    state: { unknown: '未上报', waiting_tool: '等待工具', waiting_approval: '等待审批', stop_requested: '停止待确认', partial: '部分完成', idle: '空闲', queued: '排队中', running: '运行中', done: '已完成', interrupted: '已中断', cancelled: '已取消', error: '失败', limited: '已达上限', skipped: '已跳过' },
    phase: { context: '上下文', knowledge: '知识库检索', web_search: '联网检索', attachments: '附件处理', model: '模型调用', tool: '工具调用', tools: '工具编排', collaboration: '多智能体协作', validate_output: '输出校验', mock: '模拟阶段' }
  }
} })

const agentStore = useAgentStore()
const settings = useSettingsStore()
const knowledgeStore = useKnowledgeStore()
const workspace = useAgentWorkspaceStore()
const terminalStore = useExternalTerminalStore()
const stopTerminalObserving = terminalStore.observe()
const user = useUserStore()
const selectedLocalObservationProducts = ref([...LEGACY_LOCAL_OBSERVATION_PRODUCT_IDS])
const localObservationProducts = [
  { id: 'claude-code', label: 'localProductClaude' },
  { id: 'pi-cli', label: 'localProductPi' },
  { id: 'codex', label: 'localProductCodex' }
]
const enabledLocalProducts = computed(() => enabledLocalObservationProducts(terminalStore.localSetup, user.currentUser?.id))
const canEnableLocalObservation = computed(() => selectedLocalObservationProducts.value.some(kind =>
  LOCAL_OBSERVATION_PRODUCT_IDS.includes(kind) && terminalStore.localSetup.products?.[kind]?.available === true &&
  !enabledLocalProducts.value.includes(kind)))
const canRevokeLocalObservation = computed(() => enabledLocalProducts.value.some(kind => selectedLocalObservationProducts.value.includes(kind)))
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
}, { flush: 'sync' })

async function checkLocalObservation() {
  await terminalStore.refreshLocalSetup()
  if (enabledLocalObservationProducts(terminalStore.localSetup, user.currentUser?.id).length) await terminalStore.refreshLocalProcesses()
}
async function enableLocalObservation() {
  if (!canEnableLocalObservation.value || terminalStore.localSetupBusy) return false
  return terminalStore.setupLocalObservation([...selectedLocalObservationProducts.value])
}
async function confirmRevokeLocalObservation() {
  const products = selectedLocalObservationProducts.value.filter(kind => enabledLocalProducts.value.includes(kind))
  if (!products.length || terminalStore.localSetupBusy) return false
  try {
    await ElMessageBox.confirm(t('confirmRevokeLocalObservation'), t('localSessionObservation'), {
      confirmButtonText: globalT('common.confirm'), cancelButtonText: globalT('common.cancel'), type: 'warning'
    })
    return await terminalStore.revokeLocalObservation(products)
  } catch { return false }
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
const newDisabled = computed(() => creating.value || agentStore.streaming || agentStore.switching)
const modifier = /Mac|iPad|iPhone/.test(globalThis.navigator?.platform || '') ? '⌘' : 'Ctrl+'

const searchQuery = ref('')
const sectionView = ref('all')
const treeExpanded = ref(true)
const workspaceExpanded = ref(false)
const workspaceView = ref('list')
const taskFilter = ref('all')
const terminalGuide = ref('') // '' | 'local' | 'remote'
const selectedRunKey = ref(null) // Read-only inspection pointer inside Run tab only
const feedback = ref('')

const filterTabs = computed(() => [
  { key: 'all', label: t('tab.all') },
  { key: 'pulse', label: t('tab.pulse') },
  { key: 'quire', label: t('tab.quire') },
  { key: 'splice', label: t('tab.splice') }
])

let actionGeneration = 0, listAlive = true, ownedConfirmation = null
function closeOwnedConfirmation() { if (ownedConfirmation) { ownedConfirmation = null; ElMessageBox.close?.() } }
watch(
  () => [navigationGeneration.value, activeView.value, agentStore.sessionId, user.currentUser?.id, user.currentUser, user.token],
  () => {
    ++actionGeneration
    feedback.value = ''
    selectedRunKey.value = null
    closeOwnedConfirmation()
  },
  { flush: 'sync' }
)
onBeforeUnmount(() => {
  listAlive = false
  stopTerminalObserving()
  closeRemoteHostDialog()
  ++actionGeneration
  terminalStore.clearSelectedTargetEvents()
  closeOwnedConfirmation()
})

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
const taskStateLabel = state => t('taskState.' + (['pending', 'done'].includes(state) ? state : 'unknown'))

const scopeSummaryText = computed(() => {
  const targets = workspace.scopeSelection?.targets
  if (!Array.isArray(targets) || !targets.length) return t('scopePrivateOnly')
  return t('scopeTargetsCount', { n: targets.length })
})

function cycleTaskFilter() {
  const states = ['all', 'pending', 'done']
  taskFilter.value = states[(states.indexOf(taskFilter.value) + 1) % states.length]
}

function ensureWorkspaceLoaded() {
  if (agentStore.sessionId && workspace.sessionId !== agentStore.sessionId) {
    workspace.load(agentStore.sessionId).catch(() => {})
  }
}

// Separate entering Workspace tab (default-open) from subsequent user expand/collapse toggles
// so switch, details panel, and ARIA always reflect one truthful state.
watch(sectionView, next => {
  if (next === 'splice') {
    workspaceExpanded.value = true
    ensureWorkspaceLoaded()
  }
})

watch(hasSearchQuery, active => {
  if (active) {
    workspaceExpanded.value = true
    ensureWorkspaceLoaded()
  }
})

async function toggleWorkspaceSection() {
  workspaceExpanded.value = !workspaceExpanded.value
  if (workspaceExpanded.value) ensureWorkspaceLoaded()
}

async function onToggleLocalTerminals() {
  terminalGuide.value = terminalGuide.value === 'local' ? '' : 'local'
  await terminalStore.refresh()
}

async function onToggleRemoteTerminals() {
  terminalGuide.value = terminalGuide.value === 'remote' ? '' : 'remote'
  await terminalStore.refresh()
}

async function onSelectTerminalTarget(target, group) {
  terminalGuide.value = group
  terminalStore.selectTarget(target)
  await terminalStore.loadTargetEvents(target)
}

async function onCheckMonitor() {
  if (sectionView.value !== 'all' && sectionView.value !== 'splice') sectionView.value = 'splice'
  terminalGuide.value = 'local'
  await terminalStore.refresh()
}

async function onOpenTerminalDock() {
  sectionView.value = 'splice'
  terminalGuide.value = terminalStore.remoteTargets.length && !terminalStore.localTargets.length ? 'remote' : 'local'
  await terminalStore.refresh()
}

const selectedLocalTarget = computed(() => {
  const matched = terminalStore.localTargets.find(item => item.targetId === terminalStore.selectedTargetId)
  return matched || terminalStore.localTargets[0] || null
})

const selectedRemoteTarget = computed(() => {
  const matched = terminalStore.remoteTargets.find(item => item.targetId === terminalStore.selectedTargetId)
  return matched || terminalStore.remoteTargets[0] || null
})

function targetDisplayName(target) {
  return target?.name || target?.externalSessionId || target?.kind || target?.targetId || t('unwiredShort')
}

function targetMetaLine(target) {
  return [target?.hostName || target?.hostId, target?.kind, target?.location].filter(Boolean).join(' · ')
}

function targetStateLabel(target) {
  if (!target) return t('unwiredShort')
  if (target.taskState === 'unsupported' || target.unsupportedReason) return t('claudeUnsupported')
  return [target.connectionState, target.taskState].filter(Boolean).join(' · ')
}

function terminalDotClass(target) {
  if (!target) return ''
  if (target.taskState === 'unsupported' || target.unsupportedReason) return 'is-warn'
  if (target.connectionState === 'connected') return 'is-online'
  return ''
}

const localTerminalStatusText = computed(() => {
  const connected = terminalStore.localTargets.filter(item => item.connectionState === 'connected' && item.taskState !== 'unsupported' && !item.unsupportedReason).length
  if (connected > 0) return t('connectedTargetsCount', { n: connected })
  if (terminalStore.localTargets.some(item => item.taskState === 'unsupported' || item.unsupportedReason)) return t('claudeUnsupported')
  if (terminalStore.serviceState === 'disabled') return t('terminalServiceDisabled')
  if (terminalStore.serviceState === 'unauthorized') return t('terminalUnauthorized')
  if (terminalStore.serviceState === 'unavailable') return t('terminalUnavailable')
  return t('localObserverNotConnected')
})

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

const localGuideText = computed(() => resolveTargetGuide(
  selectedLocalTarget.value,
  terminalStore.localTargets,
  terminalStore.serviceState,
  {
    disabled: t('localGuideDisabled'),
    unauthorized: t('localGuideUnauthorized'),
    unsupported: t('localGuideUnsupported'),
    ready: t('localGuideReady'),
    empty: t('localGuideEmpty')
  }
))

const remoteStatusText = computed(() => {
  const connected = terminalStore.remoteTargets.filter(item => item.connectionState === 'connected' && item.taskState !== 'unsupported' && !item.unsupportedReason).length
  if (connected > 0) return t('connectedTargetsCount', { n: connected })
  if (terminalStore.remoteTargets.some(item => item.taskState === 'unsupported' || item.unsupportedReason)) return t('claudeUnsupported')
  if (terminalStore.serviceState === 'disabled') return t('terminalServiceDisabled')
  if (terminalStore.serviceState === 'unauthorized') return t('terminalUnauthorized')
  if (terminalStore.serviceState === 'unavailable') return t('terminalUnavailable')
  return t('remoteDisconnected')
})

const remoteGuideText = computed(() => resolveTargetGuide(
  selectedRemoteTarget.value,
  terminalStore.remoteTargets,
  terminalStore.serviceState,
  {
    disabled: t('remoteGuideDisabled'),
    unauthorized: t('remoteGuideUnauthorized'),
    unsupported: t('remoteGuideUnsupported'),
    ready: t('remoteGuideReady'),
    empty: t('remoteGuideEmpty')
  }
))

const monitorButtonText = computed(() => {
  if (terminalStore.loading) return t('checking')
  if (terminalStore.localMonitorActive) return t('monitorActive')
  return t('enableMonitor')
})

const terminalDockTitle = computed(() => `${t('terminalDock')} (${t('onlineCount', { n: terminalStore.onlineCount })})`)

const enabledMcpCount = computed(() => String(workspace.mcp.owner) === String(user.currentUser?.id) ? workspace.mcp.servers.filter(server => server.enabled).length : 0)
const artifactCount = computed(() => agentStore.messages.reduce((n, msg) => n + (msg.artifacts?.length || 0), 0))

const searchInput = ref(null)
const focusSearch = () => searchInput.value?.focus()
const focusSignal = inject('agentHistoryFocusSignal', ref(0))
watch(focusSignal, focusSearch, { flush: 'post' })

onMounted(() => {
  const ticket = actionTicket()
  agentStore.loadSessions().catch(err => { if (actionCurrent(ticket)) ElMessage.error(err.message || globalT('common.failed')) })
})

function titleOf(s) { return s?.title || globalT('agent.history.untitled') }
function previewOf(s) {
  if (!s?.sessionId) return ''
  const transcript = s.sessionId === agentStore.sessionId ? agentStore.messages : agentStore.messagesBySessionId[s.sessionId]
  const last = transcript?.findLast(m => typeof m.content === 'string' && m.content.trim())
  return last?.content.trim().replace(/\s+/g, ' ').slice(0, 160) || ''
}
function createdLabel(s) {
  return s.createdAt && dayjs(s.createdAt).isValid()
    ? globalT('agent.history.createdAt', { time: settings.format(s.createdAt, 'YYYY-MM-DD HH:mm') }) : ''
}
function childSessionPreviewText(s) {
  return previewOf(s) || createdLabel(s)
}
function childSessionTooltip(s) {
  const detail = childSessionPreviewText(s)
  return detail ? `${titleOf(s)} — ${detail}` : titleOf(s)
}
function formatTime(time) {
  if (!time || !dayjs(time).isValid()) return ''
  const d = dayjs(time)
  return settings.format(time, d.isSame(dayjs(), 'day') ? 'HH:mm' : d.isSame(dayjs(), 'year') ? 'MM-DD' : 'YYYY-MM-DD')
}
function formatRunClock(time) {
  if (!time || !dayjs(time).isValid()) return t('unwiredShort')
  return settings.format(time, 'HH:mm')
}

function sessionMatchesSearch(s, query) {
  if (!query) return true
  const transcript = s.sessionId === agentStore.sessionId ? agentStore.messages : agentStore.messagesBySessionId[s.sessionId]
  return titleOf(s).toLowerCase().includes(query) || previewOf(s).toLowerCase().includes(query) ||
    (isWorkbench.value && transcript?.some(msg => typeof msg.content === 'string' && msg.content.toLowerCase().includes(query)))
}

const orderedSessions = computed(() => [...agentStore.sessions].sort((a, b) =>
  (Date.parse(b.updatedAt) || 0) - (Date.parse(a.updatedAt) || 0)))

const matchedSessions = computed(() => {
  const query = searchQuery.value.trim().toLowerCase()
  return query ? orderedSessions.value.filter(s => sessionMatchesSearch(s, query)) : orderedSessions.value
})

const activeSessionMatchesQuery = computed(() => {
  if (!agentStore.activeSession) return false
  return sessionMatchesSearch(agentStore.activeSession, searchQuery.value.trim().toLowerCase())
})

// Root obeys search query: when searching, only show root if the active session itself matches.
// When idle (no query), show root for active session or the explicit empty-session creation cue.
const showRootRow = computed(() => {
  if (!hasSearchQuery.value) return Boolean(agentStore.activeSession || !orderedSessions.value.length)
  return activeSessionMatchesQuery.value
})

// Children always exclude activeSessionId so active session never appears twice during search.
const listSessions = computed(() => {
  const activeId = agentStore.activeSession ? agentStore.sessionId : null
  return activeId ? matchedSessions.value.filter(s => s.sessionId !== activeId) : matchedSessions.value
})

// When searching, auto-reveal matched children even if the user had collapsed the tree.
const effectiveTreeExpanded = computed(() => hasSearchQuery.value ? true : treeExpanded.value)

const showSessionEmptyState = computed(() => {
  if (agentStore.sessionsLoading) return true
  if (hasSearchQuery.value) return matchedSessions.value.length === 0
  return !agentStore.activeSession && listSessions.value.length === 0
})

const activePreview = computed(() => agentStore.activeSession ? previewOf(agentStore.activeSession) : '')

// Real telemetry scoped strictly to current owner + current sessionId.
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
const selectedRunSteps = computed(() => selectedRun.value?.steps || [])
const activeRunStatus = computed(() => selectedRun.value?.status || (agentStore.streaming ? 'running' : 'idle'))

function statusToneOf(status) {
  if (status === 'done' || status === 'running') return 'is-ok'
  if (['error', 'interrupted', 'cancelled', 'limited', 'partial', 'stop_requested'].includes(status)) return 'is-warn'
  return 'is-idle'
}

const runStatusTone = computed(() => statusToneOf(activeRunStatus.value))
const modelLabel = computed(() => selectedRun.value?.model || '')
const latency = computed(() => selectedRun.value?.latestModelMs ?? null)
const canonicalUsage = computed(() => selectedRun.value?.usage || null)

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

const kbSources = computed(() => selectedRun.value?.kbSources || [])
// Strictly resolve historical/selected run KB from actual run metadata (linkedKbId / kbSources);
// never borrow the workspace's current knowledgeStore.activeKb as fake historical usage.
const selectedRunKbLabel = computed(() => {
  const used = selectedRun.value?.linkedKbId
  if (used) return knowledgeStore.kbs.find(kb => kb.kbId === used)?.name || used
  const sourceKb = kbSources.value.find(source => source.kbName || source.kbId)
  if (!sourceKb) return ''
  return sourceKb.kbName || knowledgeStore.kbs.find(kb => kb.kbId === sourceKb.kbId)?.name || sourceKb.kbId || ''
})
const workspaceKbLabel = computed(() => knowledgeStore.activeKb?.name || knowledgeStore.activeKbId || '')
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
  const request = ++selectionRequest, account = user.captureSession(), previous = agentStore.sessionId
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
  const ticket = actionTicket(), confirmation = {}
  if (!actionCurrent(ticket) || activeView.value !== 'ai' || ownedConfirmation) return
  ownedConfirmation = confirmation
  try {
    await ElMessageBox.confirm(globalT('agent.history.deleteConfirm', { name: titleOf(s) }), globalT('common.delete'), {
      confirmButtonText: globalT('common.confirm'), cancelButtonText: globalT('common.cancel'), type: 'warning', customClass: isWorkbench.value ? 'wb-overlay wb-session-confirm' : ''
    })
  } catch { return }
  finally { if (ownedConfirmation === confirmation) ownedConfirmation = null }
  if (!actionCurrent(ticket)) return
  try {
    await agentStore.deleteSession(s.sessionId)
    if (actionCurrent(ticket)) ElMessage.success(globalT('agent.history.deleted'))
  } catch (err) { if (actionCurrent(ticket)) ElMessage.error(err.message || globalT('common.failed')) }
}
</script>

<style scoped>
.agent-history :is(button, input):focus-visible { outline: 2px solid currentColor; outline-offset: -2px; }
.agent-history button:disabled { cursor: default; opacity: .55; }
.agent-history input[type='search']::-webkit-search-cancel-button { display: none; }
@media (max-width: 768px), (max-width: 1024px) and (max-height: 480px) and (pointer: coarse) {
  .agent-history input { font-size: 16px; }
  .agent-history button { min-height: 44px; }
}
</style>
