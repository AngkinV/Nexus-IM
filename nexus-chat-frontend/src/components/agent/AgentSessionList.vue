<template>
  <aside class="agent-history flex h-full min-h-0 flex-col border-r border-outline-variant/20 bg-surface-container-lowest" :class="{ 'workbench-theme': isWorkbench, 'wb-session-list': isWorkbench }" :aria-label="t('workbench')">
    <template v-if="isWorkbench">
      <div class="wb-search-wrap">
        <div class="wb-session-search">
          <svg class="wb-search-icon" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.8" aria-hidden="true"><path d="m21 21-5.197-5.197m0 0A7.5 7.5 0 1 0 5.196 5.196a7.5 7.5 0 0 0 10.607 10.607Z" stroke-linecap="round" stroke-linejoin="round" /></svg>
          <input ref="searchInput" v-model="searchQuery" type="search" autocomplete="off" aria-keyshortcuts="Meta+K Control+K" :placeholder="$t('agent.history.search')" :aria-label="t('loadedSearch')" />
          <button v-if="searchQuery" type="button" class="wb-search-clear" :title="$t('palette.clear')" :aria-label="$t('palette.clear')" @click="searchQuery = ''; focusSearch()">×</button>
        </div>
      </div>
      <div class="wb-sidebar-segments">
        <div class="wb-segment-options" role="group" :aria-label="t('views')">
          <button v-for="item in ['all','tasks','sessions']" :key="item" type="button" class="wb-seg-btn" :class="{ selected: sectionView === item }" :aria-pressed="sectionView === item" @click="sectionView = item">{{ t('view.' + item) }}</button>
        </div>
        <button v-if="!isMobile" type="button" class="wb-collapse-btn" :title="$t('leftPanel.collapseList')" :aria-label="$t('leftPanel.collapseList')" @click="toggleList">
          <svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.7" aria-hidden="true"><path d="M3.75 5.25h16.5m-16.5 13.5h16.5M9 5.25v13.5" stroke-linecap="round" stroke-linejoin="round" /></svg>
        </button>
      </div>
      <div class="wb-task-toolbar">
        <button type="button" class="wb-task-heading" :title="`${t('tasks')} · ${completedTasks}/${loadedTasks.length}`" @click="sectionView = sectionView === 'tasks' ? 'all' : 'tasks'">
          <svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.7" aria-hidden="true"><path d="M8.25 6.75h12M8.25 12h12m-12 5.25h12M3.75 6.75h.007v.008H3.75V6.75Zm.375 0a.375.375 0 1 1-.75 0 .375.375 0 0 1 .75 0ZM3.75 12h.007v.008H3.75V12Zm.375 0a.375.375 0 1 1-.75 0 .375.375 0 0 1 .75 0Zm-.375 5.25h.007v.008H3.75v-.008Zm.375 0a.375.375 0 1 1-.75 0 .375.375 0 0 1 .75 0Z" stroke-linecap="round" stroke-linejoin="round" /></svg>
          <span>{{ t('tasks') }}</span>
          <small v-if="loadedTasks.length">{{ completedTasks }}/{{ loadedTasks.length }}</small>
        </button>
        <div class="wb-task-actions">
          <button type="button" class="wb-task-icon-btn" :class="{ active: workspaceView === 'grid' }" :aria-label="t(workspaceView === 'grid' ? 'listView' : 'gridView')" :title="t(workspaceView === 'grid' ? 'listView' : 'gridView')" :aria-pressed="workspaceView === 'grid'" @click="toggleWorkspaceView">
            <svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.6" aria-hidden="true"><path d="M3.75 6A2.25 2.25 0 0 1 6 3.75h2.25A2.25 2.25 0 0 1 10.5 6v2.25a2.25 2.25 0 0 1-2.25 2.25H6a2.25 2.25 0 0 1-2.25-2.25V6ZM3.75 15.75A2.25 2.25 0 0 1 6 13.5h2.25a2.25 2.25 0 0 1 2.25 2.25V18a2.25 2.25 0 0 1-2.25 2.25H6A2.25 2.25 0 0 1 3.75 18v-2.25ZM13.5 6a2.25 2.25 0 0 1 2.25-2.25H18A2.25 2.25 0 0 1 20.25 6v2.25A2.25 2.25 0 0 1 18 10.5h-2.25a2.25 2.25 0 0 1-2.25-2.25V6ZM13.5 15.75a2.25 2.25 0 0 1 2.25-2.25H18a2.25 2.25 0 0 1 2.25 2.25V18A2.25 2.25 0 0 1 18 20.25h-2.25A2.25 2.25 0 0 1 13.5 18v-2.25Z" stroke-linecap="round" stroke-linejoin="round" /></svg>
          </button>
          <button type="button" class="wb-task-icon-btn" :class="{ active: taskFilter !== 'all' }" :aria-label="t('filter') + ': ' + t('taskState.' + taskFilter)" :title="t('filter') + ': ' + t('taskState.' + taskFilter)" @click="cycleTaskFilter">
            <svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.6" aria-hidden="true"><path d="M12 3c2.755 0 5.455.232 8.083.678.533.09.917.556.917 1.096v1.044a2.25 2.25 0 0 1-.659 1.591l-5.432 5.432a2.25 2.25 0 0 0-.659 1.591v2.927a2.25 2.25 0 0 1-1.244 2.013L9.75 21v-6.568a2.25 2.25 0 0 0-.659-1.591L3.659 7.409A2.25 2.25 0 0 1 3 5.818V4.774c0-.54.384-1.006.917-1.096A48.32 48.32 0 0 1 12 3Z" stroke-linecap="round" stroke-linejoin="round" /></svg>
          </button>
          <button type="button" class="wb-task-icon-btn" disabled :aria-label="t('githubUnwired')" :title="t('githubUnwired')">
            <svg viewBox="0 0 24 24" fill="currentColor" aria-hidden="true"><path clip-rule="evenodd" d="M12 2C6.477 2 2 6.484 2 12.017c0 4.425 2.865 8.18 6.839 9.504.5.092.682-.217.682-.483 0-.237-.008-.868-.013-1.703-2.782.605-3.369-1.343-3.369-1.343-.454-1.158-1.11-1.466-1.11-1.466-.908-.62.069-.608.069-.608 1.003.07 1.53 1.032 1.53 1.032.892 1.53 2.341 1.088 2.91.832.092-.647.35-1.088.636-1.338-2.22-.253-4.555-1.113-4.555-4.951 0-1.093.39-1.988 1.029-2.688-.103-.253-.446-1.272.098-2.65 0 0 .84-.27 2.75 1.026A9.564 9.564 0 0112 6.844c.85.004 1.705.115 2.504.337 1.909-1.296 2.747-1.027 2.747-1.027.546 1.379.202 2.398.1 2.651.64.7 1.028 1.595 1.028 2.688 0 3.848-2.339 4.695-4.566 4.943.359.309.678.92.678 1.855 0 1.338-.012 2.419-.012 2.747 0 .268.18.58.688.482A10.019 10.019 0 0022 12.017C22 6.484 17.522 2 12 2z" fill-rule="evenodd" /></svg>
          </button>
        </div>
      </div>
      <p v-if="feedback" class="wb-sidebar-feedback" role="status">{{ feedback }}</p>
      <div class="wb-sidebar-scroll">
        <section v-if="sectionView !== 'tasks'" class="wb-sidebar-group" data-purpose="bots-section" :aria-label="t('agentGroup')">
          <div class="wb-sidebar-heading" :title="`${t('sessionsBoundary')} ${t('spacesBoundary')}`">
            <span>{{ t('agentGroup') }}</span>
            <span class="wb-heading-status" :class="{ live: agentStore.streaming }" role="status">
              <span v-if="agentStore.streaming" class="wb-live-dot" aria-hidden="true"></span>
              <span>{{ agentStore.streaming ? t('oneRunning') : $t('agent.history.count', { n: agentStore.sessions.length }) }}</span>
            </span>
          </div>
          <div v-if="agentStore.sessionId" class="wb-active-card" :class="{ busy: creating || agentStore.switching }">
            <button type="button" class="wb-active-select" :disabled="creating || agentStore.switching" @click="onSelect(agentStore.sessionId)">
              <span class="wb-blob-avatar" aria-hidden="true">
                <svg viewBox="0 0 32 32" fill="none"><path d="M16 3C9.6 3 5.2 7.8 5.2 14.5c0 4.4 1.6 9.2 3.8 11.2 1.2 1.1 2.6-.3 3.8-1.1 1-.7 2-.7 3.2 0 1.2.7 2.2.7 3.2 0 1.2.8 2.6 2.2 3.8 1.1 2.2-2 3.8-6.8 3.8-11.2C26.8 7.8 22.4 3 16 3Z" fill="url(#nxSbActiveGrad)" /><circle cx="12.8" cy="14" class="wb-blob-eye" r="1.5" /><circle cx="19.2" cy="14" class="wb-blob-eye" r="1.5" /><defs><linearGradient id="nxSbActiveGrad" gradientUnits="userSpaceOnUse" x1="5" x2="27" y1="3" y2="27"><stop stop-color="#f472b6" /><stop offset="0.55" stop-color="#d946ef" /><stop offset="1" stop-color="#9333ea" /></linearGradient></defs></svg>
              </span>
              <span class="wb-session-copy">
                <span class="wb-session-title">
                  <strong>{{ titleOf(agentStore.activeSession) }}</strong>
                  <time v-if="agentStore.activeSession?.updatedAt" :datetime="agentStore.activeSession.updatedAt">{{ formatTime(agentStore.activeSession.updatedAt) }}</time>
                </span>
                <span class="wb-session-subrow">
                  <span class="wb-session-preview">{{ activePreview || t('noPreview') }}</span>
                  <span class="wb-ellipsis" aria-hidden="true">...</span>
                </span>
              </span>
            </button>
            <div v-if="agentStore.activeSession" class="wb-active-actions">
              <button type="button" class="wb-row-icon" :disabled="agentStore.switching" :title="$t('agent.history.rename')" :aria-label="$t('agent.history.rename') + ': ' + titleOf(agentStore.activeSession)" @click.stop="onRename(agentStore.activeSession)"><span class="material-symbols-outlined" aria-hidden="true">edit</span></button>
              <button type="button" class="wb-row-icon" :disabled="agentStore.switching" :title="$t('common.delete')" :aria-label="$t('common.delete') + ': ' + titleOf(agentStore.activeSession)" @click.stop="onDelete(agentStore.activeSession)"><span class="material-symbols-outlined" aria-hidden="true">delete</span></button>
            </div>
          </div>
          <ul v-if="listSessions.length" class="wb-session-rows">
            <li v-for="s in listSessions" :key="s.sessionId" :class="{ current: s.sessionId === agentStore.sessionId }">
              <button type="button" class="wb-session-select" :disabled="creating || agentStore.switching" :aria-current="s.sessionId === agentStore.sessionId ? 'true' : undefined" @click="onSelect(s.sessionId)">
                <span class="wb-session-title">
                  <svg class="wb-row-bubble" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.7" aria-hidden="true"><path d="M7.5 8.25h9m-9 3H12m-9.75 1.51c0 1.6 1.123 2.994 2.707 3.227 1.129.166 2.27.293 3.423.379.35.026.67.21.865.501L12 21l2.755-4.133a1.14 1.14 0 0 1 .865-.501 48.172 48.172 0 0 0 3.423-.379c1.584-.233 2.707-1.626 2.707-3.228V6.741c0-1.602-1.123-2.995-2.707-3.228A48.394 48.394 0 0 0 12 3c-2.392 0-4.744.175-7.043.513C3.373 3.746 2.25 5.14 2.25 6.741v6.018Z" stroke-linecap="round" stroke-linejoin="round" /></svg>
                  <strong>{{ titleOf(s) }}</strong>
                  <time v-if="s.updatedAt" :datetime="s.updatedAt">{{ formatTime(s.updatedAt) }}</time>
                </span>
                <span class="wb-session-preview wb-row-preview">{{ previewOf(s) || createdLabel(s) }}</span>
              </button>
              <div class="wb-session-row-actions">
                <button type="button" class="wb-row-icon" :disabled="agentStore.switching" :title="$t('agent.history.rename')" :aria-label="$t('agent.history.rename') + ': ' + titleOf(s)" @click="onRename(s)"><span class="material-symbols-outlined" aria-hidden="true">edit</span></button>
                <button type="button" class="wb-row-icon" :disabled="agentStore.switching" :title="$t('common.delete')" :aria-label="$t('common.delete') + ': ' + titleOf(s)" @click="onDelete(s)"><span class="material-symbols-outlined" aria-hidden="true">delete</span></button>
              </div>
            </li>
          </ul>
          <p v-else-if="!agentStore.sessionId || searchQuery.trim()" class="wb-sidebar-empty">{{ agentStore.sessionsLoading ? $t('common.loading') : searchQuery.trim() ? $t('agent.history.noMatch') : $t('agent.history.empty') }}</p>
        </section>

        <section v-if="sectionView !== 'sessions'" class="wb-sidebar-group wb-workspace-group" data-purpose="terminals-section" :aria-label="t('workspace')">
          <div class="wb-sidebar-heading">
            <span>{{ sectionView === 'tasks' ? t('workspace') : t('workspaceSection') }}</span>
            <div class="wb-section-icons">
              <button type="button" class="wb-mini-icon" :title="t('filter') + ': ' + t('taskState.' + taskFilter)" :aria-label="t('filter')" @click="cycleTaskFilter">
                <svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.8" aria-hidden="true"><path d="M3 4.5h14.25M3 9h9.75M3 13.5h5.25m5.25-.75L17.25 9m0 0L21 12.75M17.25 9v12" stroke-linecap="round" stroke-linejoin="round" /></svg>
              </button>
              <button type="button" class="wb-mini-icon" :disabled="!agentStore.sessionId" :title="t('workspace')" :aria-label="t('workspace')" @click="openAction('workspace')">
                <svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.8" aria-hidden="true"><path d="M12 4.5v15m7.5-7.5h-15" stroke-linecap="round" stroke-linejoin="round" /></svg>
              </button>
            </div>
          </div>

          <div class="wb-card-group">
            <div class="wb-card-group-head">
              <span class="wb-card-group-name"><span class="wb-sq-dot is-emerald" aria-hidden="true"></span><span>{{ t('workspace') }}</span></span>
              <span class="wb-card-group-stat is-emerald">{{ t('loadedCount', { n: loadedFiles.length + loadedTasks.length }) }}</span>
            </div>
            <p class="wb-card-group-path">{{ kbLabel || $t('agent.knowledge.selectorNone') }} · {{ t('loadedOnly') }}</p>
            <div class="wb-workspace-shortcuts">
              <button type="button" class="wb-v-card" :disabled="!agentStore.sessionId" @click="openAction('files')">
                <svg class="wb-vcard-icon is-amber" viewBox="0 0 24 24" fill="none" aria-hidden="true"><path d="M12 2.5v5.2m0 8.6v5.2M4.3 6.2l4.4 2.8m6.6 6 4.4 2.8m-15.4 0 4.4-2.8m6.6-6 4.4-2.8M2.5 12h5.2m8.6 0h5.2" stroke="currentColor" stroke-linecap="round" stroke-width="2" /></svg>
                <span class="wb-vcard-title">{{ t('files') }}</span>
                <span class="wb-vcard-sub">{{ t('filesCount', { n: loadedFiles.length }) }}</span>
              </button>
              <button type="button" class="wb-v-card" :disabled="!agentStore.sessionId" @click="openAction('tasks')">
                <svg class="wb-vcard-icon" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.7" aria-hidden="true"><path d="M9 12.75 11.25 15 15 9.75M21 12a9 9 0 1 1-18 0 9 9 0 0 1 18 0Z" stroke-linecap="round" stroke-linejoin="round" /></svg>
                <span class="wb-vcard-title">{{ t('tasks') }}</span>
                <span class="wb-vcard-sub">{{ completedTasks }}/{{ loadedTasks.length }}</span>
              </button>
            </div>
          </div>

          <div v-if="sectionView === 'tasks' || searchQuery.trim()" class="wb-local-view" :class="{ grid: workspaceView === 'grid' }">
            <h4>{{ t('tasks') }} · {{ t('taskState.' + taskFilter) }}</h4>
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

          <div class="wb-card-group wb-run-group">
            <div class="wb-card-group-head">
              <span class="wb-card-group-name"><span class="wb-sq-dot" aria-hidden="true"></span><span>{{ t('telemetry') }}</span></span>
              <span class="wb-card-group-stat" :class="{ 'is-emerald': run.summary.status === 'running' }">{{ t('state.' + run.summary.status) }}</span>
            </div>
            <p class="wb-card-group-path">{{ telemetryPath }}</p>
            <button type="button" class="wb-h-card" :title="modelLabel || t('modelUnknown')" @click="openAction('providers')">
              <span class="wb-hcard-left">
                <svg class="wb-hcard-blob" viewBox="0 0 24 24" fill="none" aria-hidden="true"><path d="M12 2.5C7.2 2.5 4 6.2 4 11.2c0 3.2 1.2 6.8 2.8 8.3.9.8 2-.2 2.9-.8.7-.5 1.5-.5 2.3 0 .8.5 1.6.5 2.3 0 .9.6 2 1.6 2.9.8 1.6-1.5 2.8-5.1 2.8-8.3 0-5-3.2-8.7-8-8.7Z" fill="url(#nxSbMiniGrad)" /><circle cx="9.6" cy="10.8" class="wb-blob-eye" r="1.1" /><circle cx="14.4" cy="10.8" class="wb-blob-eye" r="1.1" /><defs><linearGradient id="nxSbMiniGrad" gradientUnits="userSpaceOnUse" x1="4" x2="20" y1="2.5" y2="20"><stop stop-color="#f472b6" /><stop offset="1" stop-color="#9333ea" /></linearGradient></defs></svg>
                <span class="wb-hcard-copy">
                  <span class="wb-vcard-title">{{ modelLabel || t('modelUnknown') }}</span>
                  <span class="wb-vcard-sub">{{ telemetrySub }}</span>
                </span>
              </span>
              <span class="wb-hcard-meta">{{ latency != null ? `${latency}ms` : t('unwiredShort') }}</span>
            </button>
          </div>

          <div class="wb-card-group wb-terminal-slot">
            <div class="wb-card-group-head">
              <span class="wb-card-group-name"><span class="wb-sq-dot" aria-hidden="true"></span><span>{{ t('terminal') }}</span></span>
              <span class="wb-card-group-stat">{{ t('unwired') }}</span>
            </div>
            <button type="button" class="wb-terminal-pill" disabled :title="t('terminalBoundary')">
              <span>{{ t('terminalBoundary') }}</span>
            </button>
          </div>
        </section>
      </div>
      <footer class="wb-sidebar-tools" data-purpose="sidebar-footer" :aria-label="t('tools')">
        <button type="button" class="wb-foot-btn" :title="t('mcp')" :aria-label="t('mcp')" @click="openAction('mcp')">
          <svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.6" aria-hidden="true"><path d="M3.75 6A2.25 2.25 0 0 1 6 3.75h2.25A2.25 2.25 0 0 1 10.5 6v2.25a2.25 2.25 0 0 1-2.25 2.25H6a2.25 2.25 0 0 1-2.25-2.25V6ZM3.75 15.75A2.25 2.25 0 0 1 6 13.5h2.25a2.25 2.25 0 0 1 2.25 2.25V18a2.25 2.25 0 0 1-2.25 2.25H6A2.25 2.25 0 0 1 3.75 18v-2.25ZM13.5 6a2.25 2.25 0 0 1 2.25-2.25H18A2.25 2.25 0 0 1 20.25 6v2.25A2.25 2.25 0 0 1 18 10.5h-2.25a2.25 2.25 0 0 1-2.25-2.25V6ZM13.5 15.75a2.25 2.25 0 0 1 2.25-2.25H18a2.25 2.25 0 0 1 2.25 2.25V18A2.25 2.25 0 0 1 18 20.25h-2.25A2.25 2.25 0 0 1 13.5 18v-2.25Z" stroke-linecap="round" stroke-linejoin="round" /></svg>
          <span v-if="enabledMcpCount" class="wb-foot-badge">{{ enabledMcpCount }}</span>
        </button>
        <button type="button" class="wb-foot-btn" :title="t('tune')" :aria-label="t('tune')" @click="openAction('tune')">
          <svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.6" aria-hidden="true"><path d="M10.5 6h9.75M10.5 6a1.5 1.5 0 1 1-3 0m3 0a1.5 1.5 0 1 0-3 0M3.75 6H7.5m3 12h9.75m-9.75 0a1.5 1.5 0 0 1-3 0m3 0a1.5 1.5 0 0 0-3 0m-3.75 0H7.5m9-6h3.75m-3.75 0a1.5 1.5 0 0 1-3 0m3 0a1.5 1.5 0 0 0-3 0m-9.75 0h9.75" stroke-linecap="round" stroke-linejoin="round" /></svg>
        </button>
        <button type="button" class="wb-foot-btn" :title="t('providers')" :aria-label="t('providers')" @click="openAction('providers')">
          <svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.6" aria-hidden="true"><path d="M9.594 3.94c.09-.542.56-.94 1.11-.94h2.593c.55 0 1.02.398 1.11.94l.213 1.281c.063.374.313.686.645.87.074.04.147.083.22.127.325.196.72.257 1.075.124l1.217-.456a1.125 1.125 0 0 1 1.37.49l1.296 2.247a1.125 1.125 0 0 1-.26 1.431l-1.003.827c-.293.241-.438.613-.43.992a7.723 7.723 0 0 1 0 .255c-.008.378.137.75.43.991l1.004.827c.424.35.534.955.26 1.43l-1.298 2.247a1.125 1.125 0 0 1-1.369.491l-1.217-.456c-.355-.133-.75-.072-1.076.124a6.47 6.47 0 0 1-.22.128c-.331.183-.581.495-.644.869l-.213 1.281c-.09.543-.56.94-1.11.94h-2.594c-.55 0-1.019-.398-1.11-.94l-.213-1.281c-.062-.374-.312-.686-.644-.87a6.52 6.52 0 0 1-.22-.127c-.325-.196-.72-.257-1.076-.124l-1.217.456a1.125 1.125 0 0 1-1.369-.49l-1.297-2.247a1.125 1.125 0 0 1 .26-1.431l1.004-.827c.292-.24.437-.613.43-.991a6.932 6.932 0 0 1 0-.255c.007-.38-.138-.751-.43-.992l-1.004-.827a1.125 1.125 0 0 1-.26-1.43l1.297-2.247a1.125 1.125 0 0 1 1.37-.491l1.216.456c.356.133.751.072 1.076-.124.072-.044.146-.086.22-.128.332-.183.582-.495.644-.869l.214-1.28Z" stroke-linecap="round" stroke-linejoin="round" /><path d="M15 12a3 3 0 1 1-6 0 3 3 0 0 1 6 0Z" stroke-linecap="round" stroke-linejoin="round" /></svg>
        </button>
        <button type="button" class="wb-foot-btn is-ring-amber" :title="t('knowledge')" :aria-label="t('knowledge')" @click="openAction('knowledge')">
          <svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.6" aria-hidden="true"><path d="M12 6.042A8.967 8.967 0 0 0 6 3.75c-1.052 0-2.062.18-3 .512v14.25A8.987 8.987 0 0 1 6 18c2.305 0 4.408.867 6 2.292m0-14.25a8.966 8.966 0 0 1 6-2.292c1.052 0 2.062.18 3 .512v14.25A8.987 8.987 0 0 0 18 18a8.967 8.967 0 0 0-6 2.292m0-14.25v14.25" stroke-linecap="round" stroke-linejoin="round" /></svg>
        </button>
        <button type="button" class="wb-foot-btn is-amber" :disabled="!agentStore.sessionId" :title="t('memory')" :aria-label="t('memory')" @click="openAction('memory')">
          <svg viewBox="0 0 24 24" fill="none" aria-hidden="true"><path d="M12 2.5v5.2m0 8.6v5.2M4.3 6.2l4.4 2.8m6.6 6 4.4 2.8m-15.4 0 4.4-2.8m6.6-6 4.4-2.8M2.5 12h5.2m8.6 0h5.2" stroke="currentColor" stroke-linecap="round" stroke-width="2" /></svg>
        </button>
        <button type="button" class="wb-foot-btn is-sky" :disabled="!agentStore.sessionId || !artifactCount" :title="`${t('artifacts')} (${artifactCount})`" :aria-label="t('artifacts')" @click="openAction('artifacts')">
          <svg viewBox="0 0 24 24" fill="currentColor" aria-hidden="true"><path d="M12 2.5c.6 5.2 4.3 8.9 9.5 9.5-5.2.6-8.9 4.3-9.5 9.5-.6-5.2-4.3-8.9-9.5-9.5 5.2-.6 8.9-4.3 9.5-9.5Z" /></svg>
          <span v-if="artifactCount" class="wb-foot-badge">{{ artifactCount }}</span>
        </button>
      </footer>
    </template>
    <template v-else>
    <header class="flex h-14 shrink-0 items-center gap-2 border-b border-outline-variant/20 px-3">
      <span class="material-symbols-outlined text-primary" aria-hidden="true">auto_awesome</span>
      <h2 class="min-w-0 truncate text-sm font-medium text-primary">{{ t('workbench') }}</h2>
      <span class="shrink-0 rounded bg-surface-container-high px-1.5 py-0.5 font-code text-[10px] text-on-surface-variant">
        {{ $t('agent.history.count', { n: agentStore.sessions.length }) }}
      </span>
      <button v-if="!isMobile" class="icon-button ml-auto" type="button" :title="$t('leftPanel.collapseList')"
        :aria-label="$t('leftPanel.collapseList')" @click="toggleList">
        <span class="material-symbols-outlined" aria-hidden="true">keyboard_double_arrow_left</span>
      </button>
    </header>

    <div class="flex shrink-0 flex-col gap-2 border-b border-outline-variant/20 p-3">
      <button class="flex w-full items-center gap-2 rounded-md bg-surface-container px-3 py-2 text-sm font-medium text-primary hover:bg-surface-container-high"
        type="button" :disabled="newDisabled" aria-keyshortcuts="Meta+N Control+N" @click="newAgentSession">
        <span class="material-symbols-outlined text-[17px]" aria-hidden="true">add</span>
        {{ $t('agent.history.newConversation') }}
        <kbd class="ml-auto font-code text-[11px] text-on-surface-variant" aria-hidden="true">{{ modifier }}N</kbd>
      </button>
      <div class="relative flex items-center">
        <span class="material-symbols-outlined pointer-events-none absolute left-3 text-[16px] text-on-surface-variant" aria-hidden="true">search</span>
        <input ref="searchInput" v-model="searchQuery" type="search" autocomplete="off" aria-keyshortcuts="Meta+K Control+K"
          class="nx-field pl-9 pr-14"
          :placeholder="$t('agent.history.search')" :aria-label="$t('agent.history.search')" />
        <kbd v-if="!searchQuery" class="pointer-events-none absolute right-3 font-code text-[11px] text-on-surface-variant" aria-hidden="true">{{ modifier }}K</kbd>
        <button v-else type="button" class="icon-button absolute right-1" :aria-label="$t('palette.clear')" :title="$t('palette.clear')"
          @click="searchQuery = ''; focusSearch()">
          <span class="material-symbols-outlined" aria-hidden="true">close</span>
        </button>
      </div>
    </div>

    <div class="session-scroll min-h-0 flex-1 space-y-4 overflow-y-auto px-2 py-3">
      <section v-if="agentStore.sessionId" :aria-label="t('activeTask')">
        <h3 class="section-label">{{ t('activeTask') }}</h3>
        <button type="button" class="block w-full rounded-lg border border-outline-variant/40 bg-surface-container p-2.5 text-left text-sm text-primary"
          :disabled="creating || agentStore.switching" @click="onSelect(agentStore.sessionId)">
          <span class="flex items-center gap-2">
            <span class="h-1.5 w-1.5 shrink-0 rounded-full bg-current" aria-hidden="true"></span>
            <span class="min-w-0 flex-1 truncate font-medium">{{ titleOf(agentStore.activeSession) }}</span>
            <time v-if="agentStore.activeSession?.updatedAt" class="stamp" :datetime="agentStore.activeSession.updatedAt">{{ formatTime(agentStore.activeSession.updatedAt) }}</time>
          </span>
          <span v-if="activePreview" class="mt-1 block truncate pl-3.5 text-xs text-on-surface-variant">{{ activePreview }}</span>
          <span class="mt-2 flex flex-wrap items-center gap-1.5 pl-3.5 font-code text-[11px]">
            <span v-if="modelLabel" class="max-w-full truncate rounded bg-surface-container-high px-1.5 text-on-surface-variant" :title="modelLabel">{{ modelLabel }}</span>
            <span role="status" class="inline-flex items-center gap-1">
              <span v-if="run.summary.status === 'running'" aria-hidden="true" class="h-1.5 w-1.5 rounded-full bg-current motion-safe:animate-pulse"></span>
              {{ t(`state.${run.summary.status}`) }}
            </span>
          </span>
        </button>
      </section>

      <section :aria-label="t('recent')">
        <h3 class="section-label flex items-center justify-between">
          {{ t('recent') }} <span v-if="searchQuery.trim()">{{ $t('agent.history.count', { n: matchedSessions.length }) }}</span>
        </h3>
        <ul v-if="matchedSessions.length" class="space-y-1">
          <li v-for="s in matchedSessions" :key="s.sessionId" class="flex items-center rounded-md pr-0.5 hover:bg-surface-container"
            :class="{ 'bg-surface-container': s.sessionId === agentStore.sessionId }">
            <button type="button" class="min-w-0 flex-1 rounded-md px-2 py-2 text-left" :disabled="creating || agentStore.switching"
              :aria-current="s.sessionId === agentStore.sessionId ? 'true' : undefined" @click="onSelect(s.sessionId)">
              <span class="flex items-baseline gap-1.5">
                <span class="min-w-0 flex-1 truncate text-sm font-medium text-primary">{{ titleOf(s) }}</span>
                <time v-if="s.updatedAt" class="stamp" :datetime="s.updatedAt">{{ formatTime(s.updatedAt) }}</time>
              </span>
              <span class="block truncate text-xs text-on-surface-variant">{{ previewOf(s) || createdLabel(s) }}</span>
            </button>
            <button type="button" class="icon-button" :title="$t('agent.history.rename')" :aria-label="`${$t('agent.history.rename')}: ${titleOf(s)}`" @click="onRename(s)">
              <span class="material-symbols-outlined" aria-hidden="true">edit</span>
            </button>
            <button type="button" class="icon-button hover:text-error" :title="$t('common.delete')" :aria-label="`${$t('common.delete')}: ${titleOf(s)}`" @click="onDelete(s)">
              <span class="material-symbols-outlined" aria-hidden="true">delete</span>
            </button>
          </li>
        </ul>
        <p v-else class="px-2 py-5 text-center text-sm text-on-surface-variant">
          {{ agentStore.sessionsLoading ? $t('common.loading') : searchQuery.trim() ? $t('agent.history.noMatch') : $t('agent.history.empty') }}
        </p>
      </section>
    </div>

    <footer class="shrink-0 space-y-1.5 border-t border-outline-variant/25 bg-surface-container-low/70 p-3 font-code text-[11px] text-on-surface-variant">
      <div class="flex items-center justify-between gap-2">
        <span class="flex min-w-0 items-center gap-1.5 text-primary" :title="modelLabel">
          <span class="material-symbols-outlined text-[15px]" aria-hidden="true">memory</span>
          <span class="truncate">{{ modelLabel || t('modelUnknown') }}</span>
        </span>
        <span v-if="latency != null" class="shrink-0">{{ t('modelLatency', { ms: latency }) }}</span>
      </div>
      <div class="flex flex-wrap items-baseline justify-between gap-x-2">
        <span class="min-w-0 truncate">{{ kbLabel || $t('agent.knowledge.selectorNone') }}</span>
        <span v-if="inputTokens != null">{{ $t('agent.contextTokens', { n: inputTokens }) }}</span>
      </div>
      <div v-if="kbSources.length" class="truncate" :title="kbSources.map(s => s.title).filter(Boolean).join(', ')">{{ t('kbSources', kbSources.length) }}</div>
    </footer>
    </template>
  </aside>
</template>

<script setup>
import { computed, inject, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import { useI18n } from 'vue-i18n'
import { ElButton, ElMessage, ElMessageBox } from 'element-plus'
import dayjs from 'dayjs'
import { AI_ASSISTANT_CHAT_ID, useAgentStore } from '@/stores/agent'
import { useAgentProvidersStore } from '@/stores/agentProviders'
import { useChatStore } from '@/stores/chat'
import { useSettingsStore } from '@/stores/settings'
import { useKnowledgeStore } from '@/stores/knowledge'
import { useAgentWorkspaceStore } from '@/stores/agentWorkspace'
import { useUserStore } from '@/stores/user'
import { buildRunView } from './runView.js'

const { t: globalT } = useI18n({ useScope: 'global' })
const { t } = useI18n({ messages: {
  en: {
    workbench: 'AI workbench', activeTask: 'Active task', recent: 'Recent sessions', modelUnknown: 'Model not reported',
    modelLatency: 'Model: {ms} ms', kbSources: '{n} KB source | {n} KB sources',
    agentGroup: 'Agents', oneRunning: '1 running', workspaceSection: 'Workspace & Runs', loadedCount: '{n} loaded', filesCount: '{n} files', unwiredShort: '—',
    sessions:'Sessions', tasks:'Tasks', files:'Files', workspace:'Session workspace', views:'Sidebar views', view:{all:'All',tasks:'Tasks',sessions:'Sessions'}, loadedSearch:'Search loaded sessions, messages, tasks and files', loadedOnly:'Loaded only', noPreview:'No message preview', listView:'List view', gridView:'Grid view', filter:'Task status', taskState:{all:'All',pending:'Pending',done:'Done',unknown:'Not reported'}, noTasks:'No loaded tasks match this view.', noFiles:'No loaded files match this search.', loadedFile:'Loaded session file', telemetry:'Run telemetry', terminal:'Terminals', unwired:'Not connected', terminalBoundary:'Terminal & repository not connected', githubUnwired:'GitHub is not connected.', sessionsBoundary:'Sessions are flat; child-session relations are not connected.', spacesBoundary:'Spaces and additional agent presets are not connected.', tools:'Workbench tools', scope:'Reading scope', mcp:'MCP services', tune:'Tune request', providers:'Model settings', knowledge:'Knowledge bases', memory:'Session memory', artifacts:'Artifacts', actionUnavailable:'This entry is not available in the current view.',
    state: { unknown: 'Not reported', waiting_tool: 'Waiting for tool', waiting_approval: 'Waiting for approval', stop_requested: 'Stop unconfirmed', partial: 'Partially completed', idle: 'Idle', queued: 'Queued', running: 'Running', done: 'Completed', interrupted: 'Interrupted', cancelled: 'Cancelled', error: 'Failed', limited: 'Limit reached', skipped: 'Skipped' }
  },
  zh: {
    workbench: 'AI 工作台', activeTask: '当前任务', recent: '最近会话', modelUnknown: '模型未报告',
    modelLatency: '模型耗时 {ms} 毫秒', kbSources: '{n} 个知识库来源',
    agentGroup: '智能体', oneRunning: '1 运行中', workspaceSection: '工作区与运行', loadedCount: '{n} 项已加载', filesCount: '{n} 个文件', unwiredShort: '—',
    sessions:'会话', tasks:'任务', files:'文件', workspace:'会话工作区', views:'侧栏视图', view:{all:'全部',tasks:'任务',sessions:'会话'}, loadedSearch:'搜索已加载的会话、消息、任务与文件', loadedOnly:'仅已加载', noPreview:'暂无消息摘要', listView:'列表视图', gridView:'网格视图', filter:'任务状态', taskState:{all:'全部',pending:'待完成',done:'已完成',unknown:'状态未上报'}, noTasks:'当前筛选没有已加载任务。', noFiles:'当前搜索没有已加载文件。', loadedFile:'已加载会话文件', telemetry:'本轮运行', terminal:'终端', unwired:'未接入', terminalBoundary:'终端与仓库尚未接入', githubUnwired:'GitHub 尚未接入。', sessionsBoundary:'会话为平级列表，父子会话关系未接入。', spacesBoundary:'空间与其它智能体预设未接入。', tools:'工作台工具', scope:'读取范围', mcp:'MCP 服务', tune:'参数调优', providers:'模型设置', knowledge:'知识库管理', memory:'会话记忆', artifacts:'产物', actionUnavailable:'当前视图无法打开此入口。',
    state: { unknown: '未上报', waiting_tool: '等待工具', waiting_approval: '等待审批', stop_requested: '停止待确认', partial: '部分完成', idle: '空闲', queued: '排队中', running: '运行中', done: '已完成', interrupted: '已中断', cancelled: '已取消', error: '失败', limited: '已达上限', skipped: '已跳过' }
  }
} })
const agentStore = useAgentStore()
const settings = useSettingsStore()
const providersStore = useAgentProvidersStore()
const chatStore = useChatStore()
const knowledgeStore = useKnowledgeStore()
const workspace = useAgentWorkspaceStore(), user = useUserStore()
const activeView = inject('activeView', ref('ai'))
const isWorkbench = computed(() => activeView.value === 'ai')
const dispatchWorkbench = inject('openWorkbenchAction', async () => false)
const toggleList = inject('toggleList')
const isMobile = inject('isMobile', ref(false))
const newAgentSession = inject('newAgentSession')
const creating = inject('creatingAgentSession', ref(false))
const newDisabled = computed(() => creating.value || agentStore.streaming || agentStore.switching)
const modifier = /Mac|iPad|iPhone/.test(globalThis.navigator?.platform || '') ? '⌘' : 'Ctrl+'

const searchQuery = ref(''), sectionView = ref('all'), workspaceView = ref('list'), taskFilter = ref('all')
const feedback = ref('')
let actionGeneration = 0, listAlive = true
watch(() => [activeView.value, agentStore.sessionId, user.currentUser?.id, user.token], () => { ++actionGeneration; feedback.value = '' }, { flush: 'sync' })
onBeforeUnmount(() => { listAlive = false; ++actionGeneration })
function actionTicket() { return { generation: actionGeneration, account: user.captureSession(), sid: agentStore.sessionId, view: activeView.value } }
function actionCurrent(ticket) {
  const now = user.captureSession(), account = ticket.account
  return listAlive && ticket.generation === actionGeneration && ticket.sid === agentStore.sessionId && ticket.view === activeView.value &&
    now.revision === account.revision && now.owner === account.owner && now.token === account.token && now.storedToken === account.storedToken && now.storedUser === account.storedUser
}
async function openAction(action) {
  const ticket = actionTicket()
  if (!isWorkbench.value || !user.isLoggedIn) return
  try {
    const opened = await dispatchWorkbench(action, { ownerId: ticket.account.owner, sessionId: ticket.sid })
    if (actionCurrent(ticket) && !opened) feedback.value = t('actionUnavailable')
  } catch (error) { if (actionCurrent(ticket)) feedback.value = error?.message || globalT('common.failed') }
}
const loadedFiles = computed(() => workspace.sessionId === agentStore.sessionId ? workspace.attachments : [])
const loadedTasks = computed(() => workspace.sessionId === agentStore.sessionId ? workspace.tasks : [])
const completedTasks = computed(() => loadedTasks.value.filter(task => task.status === 'done').length)
const matchesQuery = text => !searchQuery.value.trim() || String(text || '').toLowerCase().includes(searchQuery.value.trim().toLowerCase())
const visibleTasks = computed(() => loadedTasks.value.filter(task => (taskFilter.value === 'all' || task.status === taskFilter.value) && matchesQuery(task.title)))
const visibleFiles = computed(() => loadedFiles.value.filter(file => matchesQuery(file.fileName)))
const taskStateLabel = state => t('taskState.' + (['pending','done'].includes(state) ? state : 'unknown'))
function toggleWorkspaceView() { workspaceView.value = workspaceView.value === 'grid' ? 'list' : 'grid'; sectionView.value = 'tasks' }
function cycleTaskFilter() { const states = ['all','pending','done']; taskFilter.value = states[(states.indexOf(taskFilter.value) + 1) % states.length]; sectionView.value = 'tasks' }
const enabledMcpCount = computed(() => String(workspace.mcp.owner) === String(user.currentUser?.id) ? workspace.mcp.servers.filter(server => server.enabled).length : 0)
const artifactCount = computed(() => agentStore.messages.reduce((n, msg) => n + (msg.artifacts?.length || 0), 0))
const searchInput = ref(null)
const focusSearch = () => searchInput.value?.focus()
const focusSignal = inject('agentHistoryFocusSignal', ref(0))
// Only an explicit request moves the caret. Mounting the pane (e.g. after switching
// sections) must leave focus wherever the user had it.
watch(focusSignal, focusSearch, { flush: 'post' })
onMounted(() => {
  // A focus request that arrived before this pane existed is served by the watcher
  // above once the signal changes; taking focus here would also fire on an ordinary
  // visit, pulling the caret out of whatever the user was in.
  const ticket = actionTicket()
  agentStore.loadSessions().catch(err => { if (actionCurrent(ticket)) ElMessage.error(err.message || globalT('common.failed')) })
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
function formatTime(time) {
  if (!time || !dayjs(time).isValid()) return ''
  const d = dayjs(time)
  // Settings → 时间显示格式 applies to every timestamp, this list included.
  return settings.format(time, d.isSame(dayjs(), 'day') ? 'HH:mm' : d.isSame(dayjs(), 'year') ? 'MM-DD' : 'YYYY-MM-DD')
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
const listSessions = computed(() => {
  if (searchQuery.value.trim()) return matchedSessions.value
  return matchedSessions.value.filter(s => s.sessionId !== agentStore.sessionId)
})
const activePreview = computed(() => previewOf({ sessionId: agentStore.sessionId }))
const activeMessage = computed(() => {
  const messages = agentStore.messages
  return (agentStore.streaming && messages.findLast(m => m.role === 'assistant' && m.status === 'streaming')) || messages.findLast(m => m.role === 'assistant')
})
const run = computed(() => {
  const m = activeMessage.value
  return buildRunView(m?.trace || [], {
    // A turn that stopped without a terminal frame has no finish reason; its own
    // recorded status (interrupted, cancelled, limited…) is what it ended as.
    live: agentStore.streaming && m?.status === 'streaming', status: m?.finishReason || m?.status,
    usage: m?.usage, sources: m?.sources
  })
})
const modelNode = computed(() => run.value.nodes.findLast(n => n.kind === 'model'))
const selectedProvider = computed(() => providersStore.getById(agentStore.activeProviderId) || providersStore.defaultProvider)
// What this run reported, or nothing. A channel's configured model says what the
// next turn would use, not what this one did; and a demo answer is not a model.
const modelLabel = computed(() => modelNode.value?.model || run.value.meta.model || '')
const latency = computed(() => Number.isFinite(modelNode.value?.ms) ? modelNode.value.ms : null)
const inputTokens = computed(() => modelNode.value?.usage?.inputTokens ?? run.value.usage?.inputTokens)
const kbSources = computed(() => run.value.sources.filter(s => s.kind === 'knowledge'))
// The knowledge base this turn actually used: its own record first, then the selection for the next one.
const kbLabel = computed(() => {
  const used = run.value.meta.linkedKbId || activeMessage.value?.linkedKbId
  return knowledgeStore.kbs.find(kb => kb.kbId === used)?.name || used || knowledgeStore.activeKb?.name || knowledgeStore.activeKbId || ''
})
const telemetryPath = computed(() => {
  const parts = [kbLabel.value || globalT('agent.knowledge.selectorNone')]
  if (inputTokens.value != null) parts.push(globalT('agent.contextTokens', { n: inputTokens.value }))
  return parts.join(' · ')
})
const telemetrySub = computed(() => {
  if (kbSources.value.length) return t('kbSources', kbSources.value.length)
  if (latency.value != null) return t('modelLatency', { ms: latency.value })
  return kbLabel.value || globalT('agent.knowledge.selectorNone')
})

async function onSelect(sid) {
  if (creating.value || agentStore.switching) return
  // The canvas opens with the tap. Waiting for the history read would leave a phone
  // on the list until the request returns, and keep it there if the request fails.
  chatStore.setActiveChat(chatStore.sortedChats.find(c => c.id === AI_ASSISTANT_CHAT_ID))
  let ticket = actionTicket()
  try {
    if (sid !== agentStore.sessionId) {
      const pending = agentStore.switchSession(sid)
      // switchSession selects synchronously; capture that intended session, not the old one.
      ticket = actionTicket()
      await pending
      if (actionCurrent(ticket)) ElMessage.success(globalT('agent.history.switched', { name: titleOf(agentStore.activeSession) }))
    }
  } catch (err) { if (actionCurrent(ticket)) ElMessage.error(err.message || globalT('common.failed')) }
}

async function onRename(s) {
  const ticket = actionTicket()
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
  if (!actionCurrent(ticket)) return
  try {
    await agentStore.renameSession(s.sessionId, next)
    if (actionCurrent(ticket)) ElMessage.success(globalT('agent.history.renamed'))
  } catch (err) { if (actionCurrent(ticket)) ElMessage.error(err.message || globalT('common.failed')) }
}

async function onDelete(s) {
  const ticket = actionTicket()
  try {
    await ElMessageBox.confirm(globalT('agent.history.deleteConfirm', { name: titleOf(s) }), globalT('common.delete'), {
      confirmButtonText: globalT('common.confirm'), cancelButtonText: globalT('common.cancel'), type: 'warning', customClass: isWorkbench.value ? 'wb-overlay wb-session-confirm' : ''
    })
  } catch { return }
  if (!actionCurrent(ticket)) return
  try {
    await agentStore.deleteSession(s.sessionId)
    if (actionCurrent(ticket)) ElMessage.success(globalT('agent.history.deleted'))
  } catch (err) { if (actionCurrent(ticket)) ElMessage.error(err.message || globalT('common.failed')) }
}
</script>

<style scoped>
.icon-button { @apply inline-flex h-8 w-8 shrink-0 items-center justify-center rounded-md text-on-surface-variant hover:bg-surface-container-high; }
.icon-button > span { font-size: 16px; }
.section-label { @apply mb-1 px-2 font-code text-[11px] uppercase tracking-wider text-on-surface-variant; }
.stamp { @apply shrink-0 font-code text-[10px] text-on-surface-variant; }
.agent-history :is(button, input):focus-visible { outline: 2px solid currentColor; outline-offset: -2px; }
.agent-history button:disabled { cursor: default; opacity: .55; }
.agent-history input[type='search']::-webkit-search-cancel-button { display: none; }
.session-scroll { scrollbar-width: thin; }
@media (max-width: 768px), (pointer: coarse) { .icon-button { min-width: 44px; min-height: 44px; } }
@media (max-width: 768px), (max-width: 1024px) and (max-height: 480px) and (pointer: coarse) { .agent-history input { font-size: 16px; } .agent-history button { min-height: 44px; } }
</style>
