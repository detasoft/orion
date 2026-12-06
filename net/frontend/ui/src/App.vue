<script setup>
import { computed, defineAsyncComponent, onMounted, onUnmounted, ref, watch } from 'vue'
import AppIcon from './components/AppIcon.vue'
import AppearancePanel from './components/AppearancePanel.vue'
import RepositoryStorage from './components/RepositoryStorage.vue'
import { createOrionClient, formatRelativeDate } from './lib/orion-api.js'
import { loadConnectionSettings, saveConnectionSettings } from './lib/connection-store.js'
import {
  applyAppearance,
  darkMediaQuery,
  loadAppearance,
  saveAppearance,
} from './lib/appearance-store.js'
import { startServerLogs } from './lib/server-logs.js'
import { vModalFocus } from './lib/modal-focus.js'

const RemoteAliases = defineAsyncComponent(() => import('./components/RemoteAliases.vue'))
const KeyMaterial = defineAsyncComponent(() => import('./components/KeyMaterial.vue'))
const ScopedLogs = defineAsyncComponent(() => import('./components/ScopedLogs.vue'))
const RecurringTasks = defineAsyncComponent(() => import('./components/RecurringTasks.vue'))
const PendingDecisions = defineAsyncComponent(() => import('./components/PendingDecisions.vue'))
const SessionTerminal = defineAsyncComponent(() => import('./components/SessionTerminal.vue'))

const allNavItems = [
  { id: 'overview', label: 'Overview', icon: 'overview' },
  { id: 'repositories', label: 'Repositories', icon: 'repository' },
  { id: 'remote-aliases', label: 'Remote aliases', icon: 'git-branch' },
  { id: 'key-material', label: 'Key material', icon: 'lock' },
  { id: 'tasks', label: 'Tasks', icon: 'activity' },
  { id: 'logs', label: 'Logs', icon: 'activity' },
  { id: 'pending-decisions', label: 'Pending decisions', icon: 'bell' },
  { id: 'people', label: 'People', icon: 'users' },
  { id: 'activity', label: 'Activity', icon: 'activity' },
  { id: 'terminal', label: 'Terminal', icon: 'terminal' },
]

const identity = ref(null)
const navItems = computed(() => identity.value?.organization
  ? allNavItems.filter((item) => item.id === 'repositories')
  : allNavItems.filter((item) => item.id === 'terminal'
    ? !identity.value || identity.value.admin
    : !['key-material', 'tasks', 'logs'].includes(item.id) || identity.value?.admin))
const signIn = ref(null)
const providerRevision = ref(0)
const SystemOidcBindings = defineAsyncComponent(() => import('./components/SystemOidcBindings.vue'))
const OrganizationOidc = defineAsyncComponent(() => import('./components/OrganizationOidc.vue'))
const OrganizationInvitations = defineAsyncComponent(() => import('./components/OrganizationInvitations.vue'))
const OrganizationSignIn = defineAsyncComponent(() => import('./components/OrganizationSignIn.vue'))
const activeView = ref('overview')
const selectedSession = ref('')
const selectedLogTask = ref('')
const search = ref('')
const appearance = ref(loadAppearance())
const appearanceOpen = ref(false)
const systemDark = ref(false)
const darkMode = computed(() => (
  appearance.value.mode === 'system' ? systemDark.value : appearance.value.mode === 'dark'
))
const sectionMenuOpen = ref(false)
const stripHidden = ref(false)
const createOpen = ref(false)
const settingsDialog = ref(null)
const submitting = ref(false)
const connectionState = ref('disconnected')
const serverSnapshot = ref({ lifecycle: '', routes: [], transports: {} })
const repositories = ref([])
const connectedActivity = ref([])
const sectionCounts = ref({})
const toast = ref(null)
const newRepository = ref({ name: '' })
const repositoryStorage = ref(null)
const settings = ref({ sshUsername: '', token: '' })
const settingsDraft = ref({ sshUsername: '', token: '' })
const draftConnectionState = ref('disconnected')
const serverLogsEnabled = ref(false)

let renewalTimer
let darkMedia = null
let stripMedia = null
let toastTimer
let api = createOrionClient()
let connectionAttempt = 0
let draftConnectionAttempt = 0

const titles = {
  overview: ['Overview', 'A quiet view of everything happening in Orion.'],
  'key-material': ['Key material', 'Inspect certificates and public information in the protected store.'],
  logs: ['Logs', 'Saved task and user logs, including complete exception traces.'],
  tasks: ['Tasks', 'Recurring operations, their schedule and execution logs.'],
  repositories: ['Repositories', 'Browse and manage source repositories.'],
  'remote-aliases': ['Remote aliases', 'Inspect upstream-backed Git access paths.'],
  'pending-decisions': ['Pending decisions', 'Review requests awaiting your response.'],
  people: ['People', 'Manage members and repository access.'],
  activity: ['Activity', 'The latest changes across your server.'],
  terminal: ['Terminal', 'Session history and live terminal output.'],
}

const currentTitle = computed(() => titles[activeView.value] ?? titles.overview)
const isConnected = computed(() => connectionState.value === 'connected')
watch([isConnected, () => identity.value?.admin, serverLogsEnabled], ([connected, admin, enabled], _, onCleanup) => {
  if (!connected || !admin || !enabled) return
  onCleanup(startServerLogs({
    client: api,
    onError(error) {
      serverLogsEnabled.value = false
      if (isAuthorizationError(error)) clearExpiredCredentials()
      showToast(error.message || 'Could not read server logs', 'error')
    },
  }))
}, { flush: 'sync' })
/** The lifecycle endpoint answers with one indented `component: STATE` line per component. */
const lifecycleSummary = computed(() => {
  const lines = serverSnapshot.value.lifecycle.split('\n').filter((line) => line.trim())
  return { running: lines.filter((line) => line.trim().endsWith('RUNNING')).length, total: lines.length }
})

/**
 * `undefined` marks a section that carries no number at all; `null` marks one whose
 * request was refused or failed, which the tile shows as a dash.
 */
function tileCount(section) {
  if (section === 'repositories') return repositories.value.length
  if (section === 'activity') return connectedActivity.value.length
  return sectionCounts.value[section]
}

const overviewTiles = computed(() => navItems.value
  .filter((item) => item.id !== 'overview')
  .map((item) => ({ ...item, note: titles[item.id]?.[1] ?? '', count: tileCount(item.id) })))

const shownRepositories = computed(() => repositories.value)
const shownActivity = computed(() => connectedActivity.value)
const filteredRepositories = computed(() => {
  const query = search.value.trim().toLowerCase()
  if (!query) return shownRepositories.value
  return shownRepositories.value.filter((repository) => {
    return repository.name.toLowerCase().includes(query)
      || repository.language.toLowerCase().includes(query)
  })
})

const serverLabel = computed(() => {
  if (connectionState.value === 'connected') return 'Connected'
  if (connectionState.value === 'checking') return 'Checking'
  if (connectionState.value === 'error') return 'Offline'
  return 'Not connected'
})

const serverName = computed(() => window.location.hostname)
const draftServerLabel = computed(() => {
  if (draftConnectionState.value === 'connected') return 'Connection verified'
  if (draftConnectionState.value === 'checking') return 'Checking'
  if (draftConnectionState.value === 'error') return 'Connection failed'
  return 'Not tested'
})

function selectView(view, event) {
  if (event.button !== 0 || event.ctrlKey || event.metaKey || event.shiftKey || event.altKey) return
  event.preventDefault()
  if (window.location.hash !== `#/${view}`) {
    window.history.pushState(null, '', `#/${view}`)
  }
  readRoute()
}

function readRoute() {
  const fragment = new URLSearchParams(window.location.hash.slice(1))
  if (fragment.has('invite') || fragment.has('onboarding')) {
    signIn.value = { invitation: fragment.get('invite') ?? '', ticket: fragment.get('onboarding') ?? '',
      scope: fragment.get('scope') === 'system' ? 'system' : 'organization',
      organization: fragment.get('scope') === 'system' ? '' : fragment.get('organization') ?? 'default' }
    window.history.replaceState(null, '', window.location.pathname + window.location.search)
  }
  const [requested, query = ''] = window.location.hash.slice(2).split('?')
  const available = identity.value ? navItems.value : allNavItems
  const view = window.location.hash.startsWith('#/') && available.some((item) => item.id === requested)
    ? requested : identity.value?.organization ? 'repositories' : 'overview'
  const session = view === 'terminal' ? new URLSearchParams(query).get('session') ?? '' : ''
  const task = view === 'logs' ? new URLSearchParams(query).get('task') ?? '' : ''
  const parameters = session ? new URLSearchParams({ session }) : task ? new URLSearchParams({ task }) : ''
  const hash = `#/${view}${parameters ? `?${parameters}` : ''}`
  if (window.location.hash !== hash) {
    window.history.replaceState(null, '', hash)
  }
  activeView.value = view
  selectedSession.value = session
  selectedLogTask.value = task
  search.value = ''
  sectionMenuOpen.value = false
}

function selectSession(session) {
  const hash = `#/terminal${session ? `?${new URLSearchParams({ session })}` : ''}`
  if (window.location.hash !== hash) window.history.pushState(null, '', hash)
  readRoute()
}

watch(identity, readRoute)

function showToast(message, kind = 'success') {
  clearTimeout(toastTimer)
  toast.value = { message, kind }
  toastTimer = setTimeout(() => {
    toast.value = null
  }, 3400)
}

function openSettings(dialog) {
  settingsDraft.value = { ...settings.value, serverLogs: serverLogsEnabled.value }
  draftConnectionState.value = 'disconnected'
  settingsDialog.value = dialog
}

function closeSettings() {
  draftConnectionAttempt += 1
  settingsDraft.value = { ...settings.value }
  draftConnectionState.value = 'disconnected'
  settingsDialog.value = null
}

function clearConnectedState(nextState = 'disconnected') {
  identity.value = null
  submitting.value = false
  serverSnapshot.value = { lifecycle: '', routes: [], transports: {} }
  repositories.value = []
  connectedActivity.value = []
  sectionCounts.value = {}
  connectionState.value = nextState
}

function clearExpiredCredentials() {
  serverLogsEnabled.value = false
  connectionAttempt += 1
  draftConnectionAttempt += 1
  draftConnectionState.value = 'disconnected'
  settings.value = { sshUsername: settings.value.sshUsername, token: '' }
  saveConnectionSettings(settings.value)
  api.dispose()
  api = createOrionClient()
  clearConnectedState()
}

function savedClient() {
  return createOrionClient({
    token: settings.value.token,
    oidc: settings.value.oidc,
    onToken(result) {
      if (settingsDraft.value.token === settings.value.token) settingsDraft.value.token = result.token
      settings.value = { ...settings.value, token: result.token,
        oidc: { expiresAt: result.expiresAt, organization: result.organization, userId: result.userId } }
      saveConnectionSettings(settings.value)
    },
    onExpired() {
      clearExpiredCredentials()
      showToast('Your session has ended. Sign in again.', 'error')
    },
  })
}

async function renewSession() {
  try {
    await api.refreshSession()
  } catch {
    // Authentication failures clear the session; temporary network failures retry on the next check.
  }
}

async function signOut() {
  const attempt = connectionAttempt
  if (settings.value.oidc) {
    try {
      await createOrionClient().logout()
    } catch {
      if (attempt !== connectionAttempt) return
      showToast('Could not sign out. Check your connection and try again.', 'error')
      return
    }
  }
  if (attempt === connectionAttempt) clearExpiredCredentials()
}

function isAuthorizationError(error) {
  return error?.status === 401 || error?.status === 403
}

function cloneUrls(repository) {
  const transports = serverSnapshot.value.transports
  const name = encodeRepositoryPath(repository.name)

  const urls = [
    cloneUrl('SSH', transports.ssh, `/${name}.git`),
    cloneUrl('HTTP', transports.http, `/r/${name}.git`),
    cloneUrl('HTTPS', transports.https, `/r/${name}.git`),
    cloneUrl('Native', transports.nativeGit, `/${name}`),
  ].filter(Boolean)
  const seen = new Set()
  return urls.filter((cloneUrl) => {
    if (seen.has(cloneUrl.url)) return false
    seen.add(cloneUrl.url)
    return true
  })
}

function encodeRepositoryPath(name) {
  return name.split('/').map(encodeURIComponent).join('/')
}

function cloneUrl(label, transport, path) {
  if (!transport?.enabled || !transport.url) return null

  try {
    const url = new URL(transport.url)
    if (label === 'SSH') {
      const username = settings.value.sshUsername.trim()
      if (!username) return null
      url.username = username
    }
    url.pathname = path
    url.search = ''
    url.hash = ''
    return {
      label: labelForProtocol(url.protocol, label),
      url: url.toString(),
      requiresBearerToken: url.protocol === 'http:' || url.protocol === 'https:',
    }
  } catch {
    return null
  }
}

function labelForProtocol(protocol, fallback) {
  return ({ 'git:': 'Native', 'http:': 'HTTP', 'https:': 'HTTPS', 'ssh:': 'SSH' })[protocol]
    ?? fallback
}

async function copyCloneUrl(cloneUrl) {
  try {
    if (!navigator.clipboard?.writeText) {
      throw new Error('Clipboard is not available')
    }
    const value = cloneUrl.requiresBearerToken
      ? authenticatedCloneCommand(cloneUrl.url)
      : cloneUrl.url
    await navigator.clipboard.writeText(value)
    showToast(cloneUrl.requiresBearerToken ? 'Token-free clone command copied' : 'Clone URL copied')
  } catch (error) {
    showToast(error.message || 'Could not copy clone URL', 'error')
  }
}

function authenticatedCloneCommand(url) {
  return `git --config-env=http.extraHeader=ORION_AUTH_HEADER clone "${url}"`
}

async function createRepository() {
  const name = newRepository.value.name
  if (!name) {
    showToast('Repository name is required', 'error')
    return
  }
  if (!isConnected.value) {
    showToast('Connect to Orion before creating a repository', 'error')
    return
  }

  submitting.value = true
  const attempt = connectionAttempt
  try {
    if (repositoryStorage.value === false) throw new Error('Choose an accessible S3 connection and location.')
    const response = await api.createRepository(name, repositoryStorage.value)
    if (attempt !== connectionAttempt) return
    if (response.created === false) {
      createOpen.value = false
      showToast('Repository already exists')
      return
    }
    const repository = {
      name,
      language: '—',
      color: '#a8b0a9',
      updated: new Date(),
      size: '0 KB',
    }
    const event = {
      actor: 'You',
      action: 'created repository',
      target: name,
      time: 'just now',
      type: 'create',
    }
    repositories.value.unshift(repository)
    connectedActivity.value.unshift(event)
    createOpen.value = false
    newRepository.value = { name: '' }
    showToast('Repository created')
  } catch (error) {
    if (attempt !== connectionAttempt) return
    if (error.status === 401) {
      clearExpiredCredentials()
      showToast('Your access token is no longer valid. Sign in again.', 'error')
      return
    }
    let message = error.message
    if (repositoryStorage.value && ['TimeoutError', 'AbortError'].includes(error.name)) {
      message = 'Creation timed out. The binding may already be saved; retry with the same name, connection and location.'
    }
    try { message = JSON.parse(message).error || message } catch { /* Plain-text errors remain readable. */ }
    showToast(message, 'error')
  } finally {
    if (attempt === connectionAttempt) submitting.value = false
  }
}

async function testConnection() {
  const attempt = ++draftConnectionAttempt
  const token = settingsDraft.value.token.trim()
  if (!token) {
    draftConnectionState.value = 'error'
    showToast('Enter an Admin API token before testing the connection.', 'error')
    return
  }
  draftConnectionState.value = 'checking'
  const candidate = createOrionClient({ token })
  try {
    await Promise.all([
      candidate.routes(),
      candidate.lifecycleState(),
      candidate.transports(),
    ])
    if (attempt === draftConnectionAttempt) {
      draftConnectionState.value = 'connected'
      showToast('Connection verified')
    }
  } catch (error) {
    if (attempt === draftConnectionAttempt) {
      draftConnectionState.value = 'error'
      showToast(error.message || 'Could not connect to Orion', 'error')
    }
  }
}

async function saveConnection() {
  connectionAttempt += 1
  draftConnectionAttempt += 1
  settings.value = {
    ...(settingsDraft.value.token.trim() === settings.value.token && settings.value.oidc
      ? { oidc: settings.value.oidc } : {}),
    sshUsername: settings.value.sshUsername,
    token: settingsDraft.value.token.trim(),
  }
  saveConnectionSettings(settings.value)
  api.dispose()
  api = savedClient()
  settingsDialog.value = null
  clearConnectedState()
  if (settings.value.token) {
    await connectSavedSettings()
    return
  }
  showToast('Connection settings saved')
}

function saveSettings() {
  settings.value = { ...settings.value, sshUsername: settingsDraft.value.sshUsername.trim() }
  serverLogsEnabled.value = !!settingsDraft.value.serverLogs
  saveConnectionSettings(settings.value)
  closeSettings()
  showToast('Settings saved')
}

/** A tile number must never fail the connection, so a refused request leaves the tile blank. */
function countOf(request, read) {
  return request.then(read, () => null)
}

async function overviewCounts() {
  const [aliases, keys, decisions, people, sessions] = await Promise.all([
    countOf(api.remoteAliases(), (response) => response.aliases.length),
    countOf(api.keyMaterial(), (response) => (response.entries ?? []).length),
    countOf(api.decisions(), (response) => response.decisions.length),
    countOf(api.systemUsers(), (response) => response.users.length),
    countOf(api.sessions(), (response) => response.sessions.length),
  ])
  return { 'remote-aliases': aliases, 'key-material': keys, 'pending-decisions': decisions,
    people, terminal: sessions }
}

async function connectSavedSettings() {
  const attempt = ++connectionAttempt
  connectionState.value = 'checking'
  try {
    const currentIdentity = await api.me()
    if (attempt !== connectionAttempt) return
    const [routes, lifecycle, transports, repositoryResponse, counts] = !currentIdentity.admin
      ? [{ routes: [] }, '', {}, await api.repositories(), {}]
      : await Promise.all([
        api.routes(),
        api.lifecycleState(),
        api.transports(),
        api.repositories(),
        overviewCounts(),
      ])
    if (attempt === connectionAttempt) {
      identity.value = currentIdentity
      serverSnapshot.value = { lifecycle, routes: routes.routes ?? [], transports }
      repositories.value = (repositoryResponse.repositories ?? []).map((repository) => ({
        name: repository.name,
        language: '—',
        color: '#a8b0a9',
        updated: new Date(),
        size: '—',
      }))
      sectionCounts.value = counts
      connectionState.value = 'connected'
      showToast('Connected to Orion')
    }
  } catch (error) {
    if (attempt !== connectionAttempt) return
    if (isAuthorizationError(error)) {
      clearExpiredCredentials()
      showToast('Your access token is no longer valid. Sign in again.', 'error')
      return
    }
    clearConnectedState('error')
    showToast(error.message || 'Could not connect to Orion', 'error')
  }
}

function followSystemMode(event) {
  systemDark.value = event.matches
}

function followStripWidth(event) {
  stripHidden.value = event.matches
  if (!event.matches) sectionMenuOpen.value = false
}

function closePopovers(event) {
  if (event.key === 'Escape') {
    appearanceOpen.value = false
    sectionMenuOpen.value = false
  }
}

function updateAppearance(next) {
  appearance.value = next
  saveAppearance(next)
  applyAppearance(next)
}

async function signedIn(result) {
  settings.value = { ...settings.value, token: result.token,
    oidc: { expiresAt: result.expiresAt, organization: result.organization, userId: result.userId } }
  saveConnectionSettings(settings.value)
  api.dispose()
  api = savedClient()
  signIn.value = null
  clearConnectedState()
  await connectSavedSettings()
}

onMounted(() => {
  renewalTimer = setInterval(renewSession, 30000)
  window.addEventListener('focus', renewSession)
  document.addEventListener('visibilitychange', renewSession)
  readRoute()
  window.addEventListener('hashchange', readRoute)
  applyAppearance(appearance.value)
  darkMedia = darkMediaQuery()
  systemDark.value = !!darkMedia?.matches
  darkMedia?.addEventListener('change', followSystemMode)
  // Below this width styles.css hides the section strip, and the switcher is the only
  // navigation left. Above it the switcher would only repeat the strip.
  stripMedia = window.matchMedia ? window.matchMedia('(max-width: 820px)') : null
  stripHidden.value = !!stripMedia?.matches
  stripMedia?.addEventListener('change', followStripWidth)
  window.addEventListener('keydown', closePopovers)
  settings.value = loadConnectionSettings()
  api.dispose()
  api = savedClient()
  if (settings.value.token) {
    connectSavedSettings()
  }
})
onUnmounted(() => {
  clearInterval(renewalTimer)
  clearTimeout(toastTimer)
  window.removeEventListener('focus', renewSession)
  window.removeEventListener('hashchange', readRoute)
  window.removeEventListener('keydown', closePopovers)
  darkMedia?.removeEventListener('change', followSystemMode)
  stripMedia?.removeEventListener('change', followStripWidth)
  document.removeEventListener('visibilitychange', renewSession)
  api.dispose()
})
</script>

<template>
  <div class="app-shell" :class="{ 'dark-mode': darkMode }">
    <OrganizationSignIn v-if="signIn" :key="signIn.ticket || signIn.invitation || ''" v-bind="signIn"
      @signed-in="signedIn" @close="signIn = null" />
    <main class="main-content">
      <header class="topbar">
        <div class="topbar-main">
          <a class="brand" href="#/overview" @click="selectView('overview', $event)">
            <span class="brand-mark"><span /></span>
            <span class="brand-name">orion</span>
          </a>
          <div class="topbar-actions">
            <button type="button" class="server-card" @click="openSettings('connection')">
              <span class="server-icon"><AppIcon name="server" :size="17" /></span>
              <span class="server-text">
                <strong>{{ serverName }}</strong>
                <small><i :class="connectionState" />{{ serverLabel }}</small>
              </span>
              <AppIcon name="chevron" :size="16" />
            </button>
            <div class="appearance-anchor">
              <button
                class="icon-button"
                aria-label="Appearance"
                :aria-expanded="appearanceOpen"
                @click="appearanceOpen = !appearanceOpen"
              >
                <AppIcon :name="darkMode ? 'sun' : 'moon'" :size="18" />
              </button>
              <template v-if="appearanceOpen">
                <Teleport to="body">
                  <div class="popover-layer" @mousedown="appearanceOpen = false"></div>
                </Teleport>
                <AppearancePanel
                  class="appearance-popover"
                  :appearance="appearance"
                  @update="updateAppearance"
                />
              </template>
            </div>
            <button class="icon-button" aria-label="Settings" @click="openSettings('cloning')">
              <AppIcon name="settings" :size="18" />
            </button>
            <button v-if="!isConnected" class="ghost-button" @click="signIn = {}">
              Sign in with OIDC
            </button>
            <button v-else class="ghost-button" @click="signOut">Sign out</button>
            <button
              class="primary-button compact"
              v-if="!identity?.organization"
              aria-label="New repository"
              :disabled="!isConnected"
              @click="createOpen = true"
            >
              <AppIcon name="plus" :size="18" />
              <span>New repository</span>
            </button>
          </div>
        </div>

        <nav class="section-strip" aria-label="Primary navigation">
          <a
            v-for="item in navItems"
            :key="item.id"
            :href="`#/${item.id}`"
            :aria-current="activeView === item.id ? 'page' : undefined"
            class="section-link"
            :class="{ active: activeView === item.id }"
            @click="selectView(item.id, $event)"
          >
            <AppIcon :name="item.icon" :size="17" />
            <span>{{ item.label }}</span>
          </a>
        </nav>
      </header>

      <div class="page">
        <section class="page-heading">
          <div class="section-switcher">
            <h1 v-if="!stripHidden">{{ currentTitle[0] }}</h1>
            <h1 v-else>
              <button
                type="button"
                class="section-title"
                :aria-expanded="sectionMenuOpen"
                @click="sectionMenuOpen = !sectionMenuOpen"
              >
                <span>{{ currentTitle[0] }}</span>
                <AppIcon name="chevron" :size="20" />
              </button>
            </h1>
            <template v-if="stripHidden && sectionMenuOpen">
              <Teleport to="body">
                <div class="popover-layer" @mousedown="sectionMenuOpen = false"></div>
              </Teleport>
              <nav class="section-menu" aria-label="Sections">
                <a
                  v-for="item in navItems"
                  :key="item.id"
                  :href="`#/${item.id}`"
                  :aria-current="activeView === item.id ? 'page' : undefined"
                  class="section-link"
                  :class="{ active: activeView === item.id }"
                  @click="selectView(item.id, $event)"
                >
                  <AppIcon :name="item.icon" :size="17" />
                  <span>{{ item.label }}</span>
                </a>
              </nav>
            </template>
            <p>{{ currentTitle[1] }}</p>
          </div>
        </section>

        <template v-if="activeView === 'overview'">
          <template v-if="isConnected">
            <section class="tile-grid" aria-label="Sections">
              <article class="tile tile-server" :title="serverSnapshot.lifecycle">
                <span class="tile-name"><AppIcon name="server" :size="17" />Server</span>
                <strong v-if="lifecycleSummary.total">
                  {{ lifecycleSummary.running }} / {{ lifecycleSummary.total }}
                </strong>
                <strong v-else class="state-value">Unknown</strong>
                <span class="tile-note">
                  components running · {{ serverSnapshot.routes.length }} registered routes
                </span>
              </article>
              <a
                v-for="tile in overviewTiles"
                :key="tile.id"
                :href="`#/${tile.id}`"
                class="tile"
                @click="selectView(tile.id, $event)"
              >
                <span class="tile-name"><AppIcon :name="tile.icon" :size="17" />{{ tile.label }}</span>
                <strong v-if="tile.count !== undefined">{{ tile.count ?? '—' }}</strong>
                <span class="tile-note">{{ tile.note }}</span>
              </a>
            </section>
            <section class="panel connected-panel">
              <div class="panel-heading">
                <div>
                  <h2>Server routes</h2>
                  <p>Verified from the connected Orion instance</p>
                </div>
              </div>
              <div class="route-list">
                <div v-for="route in serverSnapshot.routes" :key="route.urlPattern" class="route-row">
                  <code>{{ route.urlPattern }}</code><span>{{ route.methods.join(', ') }}</span>
                  <span>{{ route.authorization }}</span>
                </div>
              </div>
            </section>
          </template>
          <template v-else>
            <section class="panel connection-empty">
              <span class="modal-icon"><AppIcon name="server" :size="23" /></span>
              <h2>Connect to an Orion server</h2>
              <p>Server data is shown only after the Admin API connection has been verified.</p>
              <button class="primary-button" @click="openSettings('connection')">
                <AppIcon name="server" :size="17" />Connect to Orion
              </button>
            </section>
          </template>
        </template>

        <section v-else-if="activeView === 'repositories'" class="panel content-panel">
          <div class="content-toolbar">
            <p>
              {{ filteredRepositories.length }} repositories
              <span v-if="isConnected">reported by Orion</span>
            </p>
            <label class="search-box">
              <AppIcon name="search" :size="18" />
              <input v-model="search" type="search" placeholder="Search repositories…" />
            </label>
            <button class="primary-button" :disabled="!isConnected" @click="createOpen = true">
              <AppIcon name="plus" :size="17" />New repository
            </button>
          </div>
          <div class="repository-list expanded">
            <div v-for="repository in filteredRepositories" :key="repository.name" class="repository-row">
              <span class="repo-icon"><AppIcon name="repository" :size="19" /></span>
              <div class="repo-name">
                <strong>{{ repository.name }}</strong>
                <span><i :style="{ background: repository.color }" />{{ repository.language }}</span>
                <div class="clone-url-list" aria-label="Clone URLs">
                  <div v-for="cloneUrl in cloneUrls(repository)" :key="cloneUrl.url" class="clone-url">
                    <b>{{ cloneUrl.label }}</b>
                    <code>{{ cloneUrl.url }}</code>
                    <button
                      class="icon-button subtle"
                      :aria-label="cloneUrl.requiresBearerToken
                        ? `Copy token-free ${cloneUrl.label} clone command`
                        : `Copy ${cloneUrl.label} clone URL`"
                      @click="copyCloneUrl(cloneUrl)"
                    >
                      <AppIcon name="copy" :size="14" />
                    </button>
                  </div>
                </div>
                <p v-if="cloneUrls(repository).some((url) => url.requiresBearerToken)" class="clone-note">
                  HTTP(S): securely set `ORION_AUTH_HEADER` to `Authorization: Bearer …`, then copy
                  the token-free command. It works in POSIX shells and PowerShell; cmd.exe is not
                  supported for encoded repository paths.
                </p>
              </div>
              <span class="repo-update">Updated {{ formatRelativeDate(repository.updated) }}</span>
              <span class="repo-size">{{ repository.size }}</span>
            </div>
            <div v-if="!filteredRepositories.length" class="empty-state">
              <AppIcon name="search" :size="28" />
              <h3>{{ isConnected ? 'No repositories found' : 'Connect to Orion first' }}</h3>
              <p>
                {{ isConnected
                  ? 'Create a repository to get started.'
                  : 'No repository data is stored in the interface.' }}
              </p>
            </div>
          </div>
        </section>

        <template v-else-if="activeView === 'remote-aliases'">
          <RemoteAliases
            v-if="isConnected"
            :token="settings.token"
            @authorization-error="clearExpiredCredentials"
          />
          <div v-else class="empty-state panel">
            <h3>Connect to Orion first</h3>
            <p>Click the server card to connect and inspect remote aliases.</p>
          </div>
        </template>

        <template v-else-if="activeView === 'key-material'">
          <KeyMaterial v-if="isConnected && identity?.admin" :token="settings.token"
            @authorization-error="clearExpiredCredentials" />
          <div v-else class="empty-state panel">
            <h3>Connect as an administrator</h3>
            <p>Click the server card to connect and inspect key material.</p>
          </div>
        </template>

        <template v-else-if="activeView === 'tasks'">
          <RecurringTasks v-if="isConnected && identity?.admin" :token="settings.token"
            @authorization-error="clearExpiredCredentials" />
          <div v-else class="empty-state panel">
            <h3>Connect as an administrator</h3>
            <p>Click the server card to connect and inspect recurring tasks.</p>
          </div>
        </template>

        <template v-else-if="activeView === 'logs'">
          <ScopedLogs v-if="isConnected && identity?.admin" :token="settings.token" :task-id="selectedLogTask"
            :key="selectedLogTask"
            @authorization-error="clearExpiredCredentials" />
        </template>

        <template v-else-if="activeView === 'pending-decisions'">
          <PendingDecisions
            v-if="isConnected"
            :token="settings.token"
            @authorization-error="clearExpiredCredentials"
          />
          <div v-else class="empty-state panel">
            <h3>Connect to Orion first</h3>
            <p>Click the server card to connect and review pending decisions.</p>
          </div>
        </template>

        <section v-else-if="activeView === 'people'" class="people-grid">
          <SystemOidcBindings v-if="isConnected && identity?.admin" :key="settings.token" :token="settings.token"
            @authorization-error="clearExpiredCredentials" />
          <OrganizationOidc v-if="isConnected && identity?.admin" :key="settings.token" :token="settings.token"
            @saved="providerRevision++" @authorization-error="clearExpiredCredentials" />
          <OrganizationInvitations v-if="isConnected && identity?.admin" :key="providerRevision" :token="settings.token"
            @authorization-error="clearExpiredCredentials" />
          <div v-else class="empty-state panel"><h3>Connect as an administrator to invite users</h3></div>
        </section>

        <template v-else-if="activeView === 'terminal'">
          <SessionTerminal
            v-if="isConnected && identity?.admin"
            :token="settings.token"
            :session-id="selectedSession"
            @select-session="selectSession"
            @authorization-error="clearExpiredCredentials"
          />
          <div v-else class="empty-state panel">
            <h3>Connect to Orion first</h3>
            <p>Connect as an administrator using the server card, then choose a session.</p>
          </div>
        </template>

        <section v-else class="panel content-panel activity-page">
          <div
            v-for="event in shownActivity"
            :key="`${event.target}-${event.time}`"
            class="activity-row large"
          >
            <span class="event-icon" :class="event.type">
              <AppIcon :name="event.type === 'access' ? 'lock' : 'git-branch'" :size="18" />
            </span>
            <p>
              <strong>{{ event.actor }}</strong> {{ event.action }} <b>{{ event.target }}</b>
              <small>{{ event.time }}</small>
            </p>
          </div>
          <div v-if="!shownActivity.length" class="empty-state">
            <AppIcon name="activity" :size="28" />
            <h3>{{ isConnected ? 'No activity data is exposed by this API' : 'Connect to Orion first' }}</h3>
            <p>
              {{ isConnected
                ? 'New repositories created in this session will be recorded here.'
                : 'No activity data is stored in the interface.' }}
            </p>
          </div>
        </section>
      </div>
    </main>

    <div v-if="createOpen" class="modal-layer" @mousedown.self="!(submitting && repositoryStorage) && (createOpen = false)">
      <form
        v-modal-focus
        class="modal"
        role="dialog"
        aria-modal="true"
        aria-labelledby="create-repository-title"
        @keydown.esc="!(submitting && repositoryStorage) && (createOpen = false)"
        @submit.prevent="createRepository"
      >
        <button
          type="button"
          class="icon-button close-button"
          aria-label="Close"
          :disabled="submitting && !!repositoryStorage"
          @click="createOpen = false"
        >
          <AppIcon name="close" />
        </button>
        <span class="modal-icon"><AppIcon name="repository" :size="23" /></span>
        <h2 id="create-repository-title">Create a repository</h2>
        <p>Start a new project on your Orion server.</p>
        <label>
          Repository name<input v-model="newRepository.name" :disabled="submitting" autofocus placeholder="team/project" />
        </label>
        <RepositoryStorage :client="api" :organization="identity?.organization || newRepository.name.split('/')[0]"
          :admin="!!identity?.admin" :disabled="submitting" @change="repositoryStorage = $event" />
        <div class="modal-actions">
          <button type="button" class="secondary-button" :disabled="submitting && !!repositoryStorage"
            @click="createOpen = false">Cancel</button>
          <button class="primary-button" :disabled="submitting || repositoryStorage === false">
            <span v-if="submitting" class="spinner" />
            {{ submitting ? 'Creating…' : 'Create repository' }}
          </button>
        </div>
      </form>
    </div>

    <div v-if="settingsDialog" class="modal-layer" @mousedown.self="closeSettings">
      <form
        v-modal-focus
        class="modal"
        role="dialog"
        aria-modal="true"
        aria-labelledby="settings-title"
        @keydown.esc="closeSettings"
        @submit.prevent="settingsDialog === 'connection' ? saveConnection() : saveSettings()"
      >
        <button
          type="button"
          class="icon-button close-button"
          aria-label="Close"
          @click="closeSettings"
        >
          <AppIcon name="close" />
        </button>
        <template v-if="settingsDialog === 'connection'">
          <span class="modal-icon"><AppIcon name="server" :size="23" /></span>
          <h2 id="settings-title">Connect to Orion</h2>
          <p>Use the current Orion server and an Admin API token to view verified server data.</p>
          <label>
            Admin token
            <input v-model="settingsDraft.token" autofocus type="password" placeholder="Bearer token" />
          </label>
          <div class="connection-result" :class="draftConnectionState">
            <i /><span>{{ draftServerLabel }}</span>
          </div>
          <div class="modal-actions split">
            <button
              type="button"
              class="secondary-button"
              :disabled="draftConnectionState === 'checking'"
              @click="testConnection"
            >
              Test connection
            </button>
            <button class="primary-button" :disabled="draftConnectionState === 'checking'">Save connection</button>
          </div>
        </template>
        <template v-else>
          <span class="modal-icon"><AppIcon name="git-branch" :size="23" /></span>
          <h2 id="settings-title">Settings</h2>
          <p>SSH username is used only in SSH clone URLs. Leave it empty to hide SSH clone links.</p>
          <label>
            SSH username<input v-model="settingsDraft.sshUsername" autofocus placeholder="Your Orion username" />
          </label>
          <label v-if="isConnected && identity?.admin" class="switch-row">
            <div>
              <strong>Server logs in browser console</strong>
              <small>Show Logback output in DevTools → Console for this page.</small>
            </div>
            <input v-model="settingsDraft.serverLogs" type="checkbox" aria-label="Server logs in browser console" />
            <i aria-hidden="true" />
          </label>
          <div class="modal-actions">
            <button type="button" class="secondary-button" @click="closeSettings">Cancel</button>
            <button class="primary-button">Save settings</button>
          </div>
        </template>
      </form>
    </div>

    <Transition name="toast">
      <div v-if="toast" class="toast" :class="toast.kind" role="status" aria-live="polite">
        <span><AppIcon :name="toast.kind === 'error' ? 'close' : 'check'" :size="16" /></span>
        {{ toast.message }}
      </div>
    </Transition>
  </div>
</template>
