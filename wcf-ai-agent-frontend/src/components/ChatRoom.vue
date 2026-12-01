<script setup>
import { computed, nextTick, onBeforeUnmount, ref } from 'vue'

import AppIcon from '@/components/AppIcon.vue'
import { useSessions } from '@/composables/useSessions'

/**
 * 通用聊天室组件（页面 1 / 页面 2 复用），仿设计稿的卡片式布局：
 * - 左侧边栏：品牌区 + 新建会话按钮 + 历史会话列表（后端 MySQL 持久化，可切换）；
 * - 右侧聊天区：AI 消息在左（白底气泡 + “AI/♥”头像）、用户消息在右（主题色气泡 + “你”头像），气泡下带时间戳；
 * - 底部：快捷提问 chips + 大输入框 + 渐变发送按钮；
 * - 主题：manus 蓝色科技风（顶部通栏标题、底部通栏输入区）、love 粉色温柔风（品牌在侧边栏、输入区只在聊天列下方）。
 *
 * 流式输出两种模式：
 * - 合并模式（默认）：所有 SSE 数据流入同一个气泡，打字机效果（AI 恋爱大师）；
 * - 分气泡模式（perEventBubble）：每条 SSE 消息是一个完整步骤，独占一个气泡（AI 超级智能体）。
 *
 * 浏览器端 Axios（XHR）无法读取流式响应，SSE 使用原生 EventSource，
 * 由各应用页面通过 createEventSource(message, chatId) 传入各自的连接方式。
 */
const props = defineProps({
  /** 应用名称（侧边栏/顶部标题） */
  title: { type: String, required: true },
  /** 品牌副标题 */
  subtitle: { type: String, default: '' },
  /** 聊天区标题旁的标语（love 主题的会话头部展示） */
  tagline: { type: String, default: '' },
  /** 主题：manus 蓝色科技风 | love 粉色温柔风 */
  theme: { type: String, default: 'manus' },
  /** 应用标识：会话历史按应用隔离存储（后端 agent_chat_session.app_key），不同应用不能重复 */
  appKey: { type: String, required: true },
  /** 进入新会话时 AI 的欢迎语 */
  welcomeMessage: { type: String, default: '' },
  /** 输入框占位文案 */
  inputPlaceholder: { type: String, default: '输入你的问题，Enter 发送' },
  /** 空会话时的快捷提问 */
  quickPrompts: { type: Array, default: () => [] },
  /** 每条 SSE 消息是否单独渲染一个气泡（Manus 的步骤日志需要开启） */
  perEventBubble: { type: Boolean, default: false },
  /** 创建 SSE 连接：入参为用户消息和会话 id（即 chatId），返回 EventSource 实例 */
  createEventSource: { type: Function, required: true },
})

const isLoveTheme = computed(() => props.theme === 'love')

// ---------- 角色头像（恋爱主题） ----------
// 豆包生成的角色头像图放在 src/assets/avatars/ 下即可自动启用：
//   love-ai.png（女生，AI 恋爱大师张知安） / love-user.png（男生，用户）
// 文件不存在时回退到原有的爱心图标 / 「你」文字头像
const avatarAssets = import.meta.glob('../assets/avatars/love-*.{png,jpg,jpeg,webp}', {
  eager: true,
  import: 'default',
})
function findAvatarAsset(keyword) {
  const hit = Object.entries(avatarAssets).find(([path]) => path.includes(keyword))
  return hit ? hit[1] : ''
}
const loveAiAvatar = findAvatarAsset('love-ai')
const loveUserAvatar = findAvatarAsset('love-user')

// ---------- 会话管理 ----------
const { sessions, activeId, messages, createTime, newSession, switchSession, removeSession, touchSession, syncMessages, init } =
  useSessions(props.appKey, () => props.welcomeMessage)

init()

const activeSessionTitle = computed(
  () => sessions.value.find((s) => s.id === activeId.value)?.title || props.title,
)

// ---------- 聊天状态 ----------
const userInput = ref('')
const isStreaming = ref(false)
const messageListRef = ref(null)
const inputRef = ref(null)

// ---------- 以下为无需响应式的内部状态 ----------
// 当前打开的 SSE 连接，离开页面 / 停止对话时需要关闭
let currentEventSource = null
// 打字机定时器
let typeTimer = null
// 打字机缓冲区：后端推送的文本先进缓冲区，再由定时器逐段输出到气泡
let pendingText = ''
/**
 * 正在输出的 AI 消息。
 * 注意：必须保存从 messages.value 中取出的“响应式代理”对象！
 * 若直接修改 push 进数组的原始对象，Vue 侦测不到变化，气泡不会实时刷新。
 */
let currentAiMessage = null
// SSE 流是否已结束（结束后等缓冲区输出完才算本轮完成）
let streamClosed = false
// 上次持久化消息的时间戳（流式输出过程中节流持久化）
let lastPersistAt = 0
// 收到最后一条 SSE 数据的时间（用于空闲超时检测）
let lastDataAt = 0
// 连接持续 3 分钟没有任何数据视为失联，主动收尾
const INACTIVITY_TIMEOUT = 180000

const TYPE_INTERVAL = 30 // 每 30ms 输出一批字符

function scrollToBottom() {
  nextTick(() => {
    const el = messageListRef.value
    if (el) {
      el.scrollTop = el.scrollHeight
    }
  })
}

/** 发送消息：先追加用户消息和 AI 占位消息，再通过 SSE 流式接收 AI 回复 */
function handleSend() {
  const message = userInput.value.trim()
  if (!message || isStreaming.value) {
    return
  }
  userInput.value = ''
  resizeInput()
  messages.value.push({ role: 'user', content: message, time: createTime() })

  // 放入占位的 AI 消息，并保存它的响应式代理，后续所有更新都通过该代理进行
  messages.value.push({ role: 'ai', content: '', loading: true, time: createTime() })
  currentAiMessage = messages.value[messages.value.length - 1]

  pendingText = ''
  streamClosed = false
  isStreaming.value = true
  // 更新会话标题/时间，并把这条用户消息同步到后端
  touchSession(message)
  syncMessages()
  lastPersistAt = Date.now()
  lastDataAt = Date.now()
  scrollToBottom()

  let eventSource
  try {
    eventSource = props.createEventSource(message, activeId.value)
  } catch (error) {
    console.error('创建 SSE 连接失败', error)
    finalizeStream('创建连接失败，请检查后端服务是否已启动')
    return
  }
  currentEventSource = eventSource

  // 每收到一段数据先进入缓冲区，由打字机定时器平滑地输出到气泡
  eventSource.onmessage = (event) => {
    // 后端发送的流式结束标记：视为正常结束并主动关闭连接，
    // 避免 EventSource 在流结束后自动重连、导致智能体被重复执行
    if (event.data === '[DONE]') {
      handleStreamEnd(true)
      return
    }
    lastDataAt = Date.now()
    if (!event.data) {
      return
    }
    if (props.perEventBubble) {
      // 分气泡模式：每条 SSE 消息都是一个完整步骤
      if (currentAiMessage && !currentAiMessage.content && !pendingText) {
        // 当前是 handleSend 创建的、还没输出过内容的占位气泡，直接复用它
        pendingText = event.data
      } else {
        // 先把上一个气泡立即输出完，再为新消息单独开一个气泡
        flushPendingTextImmediately()
        messages.value.push({ role: 'ai', content: '', loading: true, time: createTime() })
        currentAiMessage = messages.value[messages.value.length - 1]
        pendingText = event.data
      }
      scrollToBottom()
    } else {
      // 合并模式：数据先进缓冲区，由打字机定时器平滑地输出到同一个气泡
      pendingText += event.data
    }
  }

  // 服务端结束流或连接异常时都会触发 error：必须手动 close，否则浏览器会自动重连
  eventSource.onerror = handleStreamEnd

  // 启动打字机定时器：负责把缓冲区文本平滑输出到气泡，以及流结束后的收尾检测
  startTypewriter()
}

/** 启动打字机定时器 */
function startTypewriter() {
  typeTimer = setInterval(flushTypewriter, TYPE_INTERVAL)
}

/** 定时把缓冲区里的文本逐段输出到气泡中（打字机效果） */
function flushTypewriter() {
  if (!currentAiMessage) {
    return
  }
  if (pendingText) {
    // 自适应速率：积压越多输出越快，保证流畅的同时不会越攒越多
    const step = Math.max(2, Math.ceil(pendingText.length / 15))
    currentAiMessage.content += pendingText.slice(0, step)
    pendingText = pendingText.slice(step)
    scrollToBottom()
    // 流式过程中节流同步（每 2 秒），页面意外关闭也不丢已生成内容
    const now = Date.now()
    if (now - lastPersistAt > 2000) {
      lastPersistAt = now
      syncMessages()
    }
  }
  // 兜底 1：个别场景（如经代理的长连接中断）下连接已关闭但浏览器未触发 onerror，
  // 这里主动检测连接状态并收尾，避免界面一直卡在“输出中”
  if (!streamClosed && currentEventSource && currentEventSource.readyState === EventSource.CLOSED) {
    handleStreamEnd()
  }
  // 兜底 2：连接长时间没有任何数据（被静默挂起，readyState 一直是 OPEN），超时主动收尾
  if (!streamClosed && currentEventSource && Date.now() - lastDataAt > INACTIVITY_TIMEOUT) {
    handleStreamEnd(false, '连接长时间无响应，已自动断开，请稍后重试')
  }
  // 流已结束且缓冲区也输出完毕，本轮对话才算真正完成
  if (streamClosed && !pendingText) {
    finalizeStream()
  }
}

/** SSE 流结束（收到结束标记 / 连接异常 / 连接被关闭 / 空闲超时）：统一收尾 */
function handleStreamEnd(isCleanEnd = false, errorText = '连接中断或后端服务未启动，请稍后重试') {
  if (currentEventSource) {
    currentEventSource.close()
    currentEventSource = null
  }
  if (!isCleanEnd && !currentAiMessage.content && !pendingText) {
    // 非正常结束且一条数据都没收到，视为连接失败，立即提示错误
    finalizeStream(errorText)
    return
  }
  // 已收到过数据（或服务端正常结束）：等缓冲区输出完毕再收尾
  streamClosed = true
}

/** 立即把缓冲区中的剩余文本全部输出到当前气泡（用于切换气泡/收尾时） */
function flushPendingTextImmediately() {
  if (!currentAiMessage) {
    return
  }
  if (pendingText) {
    currentAiMessage.content += pendingText
    pendingText = ''
  }
  currentAiMessage.loading = false
  scrollToBottom()
}

/** 结束本轮对话：关闭连接、停止打字机、持久化并重置状态 */
function finalizeStream(errorText = '') {
  if (currentEventSource) {
    currentEventSource.close()
    currentEventSource = null
  }
  if (typeTimer) {
    clearInterval(typeTimer)
    typeTimer = null
  }
  if (currentAiMessage) {
    currentAiMessage.loading = false
    if (errorText && !currentAiMessage.content) {
      currentAiMessage.error = true
      currentAiMessage.content = errorText
    }
  }
  currentAiMessage = null
  pendingText = ''
  streamClosed = false
  isStreaming.value = false
  syncMessages()
  scrollToBottom()
}

/** 手动停止本轮对话 */
function handleStop() {
  if (currentAiMessage && !currentAiMessage.content && !pendingText) {
    if (props.perEventBubble && messages.value[messages.value.length - 1] === currentAiMessage) {
      // 分气泡模式下，还没输出内容的空占位气泡直接移除
      messages.value.pop()
    } else {
      currentAiMessage.content = '（已停止生成）'
    }
  }
  finalizeStream()
}

/** 新建会话：若正在输出则先结束当前对话 */
async function handleNewSession() {
  finalizeStream()
  await newSession()
  scrollToBottom()
}

/** 切换历史会话 */
async function handleSwitchSession(id) {
  if (id === activeId.value) {
    return
  }
  finalizeStream()
  await switchSession(id)
  scrollToBottom()
}

/** 点击快捷提问直接发送 */
function handleQuickPrompt(prompt) {
  if (isStreaming.value) {
    return
  }
  userInput.value = prompt
  handleSend()
}

// ---------- 删除历史会话 ----------
const deleteTarget = ref(null) // 待确认删除的会话

/** 点击会话条目右上角的叉按钮：弹出确认框 */
function confirmDeleteSession(session) {
  deleteTarget.value = session
}

/** 确认删除：若删除的是正在输出的当前会话，先结束本轮对话 */
async function handleDeleteSession() {
  const target = deleteTarget.value
  if (!target) {
    return
  }
  deleteTarget.value = null
  if (target.id === activeId.value) {
    finalizeStream()
  }
  await removeSession(target.id)
  scrollToBottom()
}

/** 输入框高度自适应（最多 160px） */
function resizeInput() {
  const el = inputRef.value
  if (!el) {
    return
  }
  el.style.height = 'auto'
  el.style.height = `${Math.min(el.scrollHeight, 160)}px`
}

// ---------- 工具结果富文本渲染（AI 超级智能体的步骤日志） ----------
// 匹配 "Step N: 工具 xxx 返回的结果：" 段落标记（捕获步骤序号与工具名）。
// 同一步骤内模型调用多个工具时，act() 会把多个工具结果用换行拼接，
// 第二个工具结果没有 Step 前缀，因此也要匹配行首的 "工具 xxx 返回的结果："（次级标记）
const STEP_TOOL_RE = /Step\s*(\d+)\s*[:：]\s*工具\s*([\w-]+)\s*返回的结果\s*[:：]?\s*|\n工具\s*([\w-]+)\s*返回的结果\s*[:：]?\s*/g

/** 把字面量 \n 转成真实换行（工具返回的 JSON/HTML 里常带转义换行） */
function unescapeNewlines(text) {
  return (text || '').replace(/\\n/g, '\n')
}

/** 气泡纯文本显示：未开启结构化渲染时也保证 \n 换行 */
function displayText(content) {
  return unescapeNewlines(content)
}

/** 把气泡内容解析为结构化块；没有工具步骤标记时返回 null，走纯文本渲染 */
function parseBlocks(content) {
  if (!content) {
    return null
  }
  const markers = []
  let m
  STEP_TOOL_RE.lastIndex = 0
  while ((m = STEP_TOOL_RE.exec(content)) !== null) {
    markers.push({
      index: m.index,
      end: m.index + m[0].length,
      step: m[1] || '',
      tool: m[2] || m[3],
    })
  }
  if (!markers.length) {
    return null
  }
  // 次级标记（同一步骤内的其他工具结果）沿用最近一次出现的步骤号
  let lastStep = ''
  markers.forEach((marker) => {
    if (marker.step) {
      lastStep = marker.step
    } else {
      marker.step = lastStep
    }
  })
  const blocks = []
  if (markers[0].index > 0) {
    blocks.push({ type: 'text', text: unescapeNewlines(content.slice(0, markers[0].index).trim()) })
  }
  markers.forEach((cur, i) => {
    const next = markers[i + 1]
    const payload = content.slice(cur.end, next ? next.index : content.length).trim()
    blocks.push(buildToolBlock(cur.step, cur.tool, payload))
  })
  return blocks
}

/**
 * Spring AI 会把普通工具的返回值统一 JSON 编码（DefaultToolCallResultConverter → JsonParser.toJson），
 * 因此前端拿到的 payload 是形如 "..." 的 JSON 字符串字面量：内部引号、换行均被转义。
 * 这里先解码还原为真实内容；不是 JSON 字面量时原样返回。
 */
function decodeJsonStringLiteral(raw) {
  const text = (raw || '').trim()
  if (!text.startsWith('"')) {
    return text
  }
  try {
    return JSON.parse(text)
  } catch (error) {
    // 解码失败有两种可能：打字机输出中 JSON 尚未传完（忽略即可，按原文展示）；
    // 或后端对超长结果做了截断、结尾引号丢失（结尾形如 "...[结果过长已截断...]"）。
    // 后者补齐结尾引号后重试；仍失败则按原文展示
    if (!text.endsWith('"')) {
      try {
        // 去掉末尾可能残缺的转义序列（如被截断在转义符中间的孤立反斜杠）
        const cleaned = text.replace(/\\+$/, (slashes) => (slashes.length % 2 ? slashes.slice(0, -1) : slashes))
        return JSON.parse(cleaned + '"')
      } catch (error2) {
        return text
      }
    }
    return text
  }
}

/** 尝试把文本解析成 JSON 对象/数组；不是合法 JSON 时返回 null */
function tryParseJson(text) {
  const value = (text || '').trim()
  if (!value.startsWith('{') && !value.startsWith('[')) {
    return null
  }
  try {
    return JSON.parse(value)
  } catch (error) {
    return null
  }
}

/**
 * MCP 工具的返回值是 CallToolResult.content 的 JSON 数组，形如：
 *   [{"type":"text","text":"{\"status\":\"1\",...}"}]
 * 这里提取其中的全部文本内容并拼接；不是该结构时返回 null（交给普通工具逻辑处理）。
 */
function extractMcpText(payload) {
  const arr = tryParseJson(payload)
  if (!Array.isArray(arr) || !arr.length) {
    return null
  }
  const texts = []
  for (const item of arr) {
    if (!item || typeof item !== 'object' || Array.isArray(item)) {
      return null
    }
    if (typeof item.text === 'string') {
      texts.push(item.text)
      continue
    }
    // 图片、资源等非文本内容忽略，不影响其余文本
    if (item.type && item.type !== 'text') {
      continue
    }
    return null
  }
  return texts.join('\n')
}

/** 文本本身是 JSON 时格式化输出（缩进），避免展示一大坨转义的 JSON 字符串 */
function prettyPrintJson(text) {
  const value = (text || '').trim()
  const parsed = tryParseJson(value)
  return parsed ? JSON.stringify(parsed, null, 2) : text
}

/**
 * 统一解码工具返回值：
 * 1. 普通工具：解码 Spring AI 生成的 JSON 字符串字面量；
 * 2. MCP 工具：从 [{type:'text', text:'...'}] 中取出真正的文本内容；
 * 3. 文本内容是 JSON（如高德接口返回）时缩进格式化，便于阅读。
 */
function decodeToolPayload(payload) {
  let text = decodeJsonStringLiteral(payload)
  const mcpText = extractMcpText(text)
  if (mcpText !== null) {
    // MCP 文本内容偶尔会被再次 JSON 编码（形如 "..."），这里一并解码
    text = decodeJsonStringLiteral(mcpText)
  }
  return prettyPrintJson(text)
}

/** 解析高德周边搜索（poiSearchAround / poiSearchByText 等）结果中的 POI 列表 */
function parseAmapPois(payload) {
  const obj = tryParseJson(payload)
  if (!obj || !Array.isArray(obj.pois)) {
    return null
  }
  const items = obj.pois
    .map((poi) => ({
      name: typeof poi.name === 'string' ? poi.name : '',
      address: typeof poi.address === 'string' ? poi.address : '',
      distance: poi.distance ? `${poi.distance} 米` : '',
      type: typeof poi.type === 'string' ? poi.type : '',
    }))
    .filter((poi) => poi.name)
  if (!items.length) {
    const status = typeof obj.status === 'string' ? obj.status : ''
    const info = typeof obj.info === 'string' ? obj.info : ''
    return {
      empty: true,
      failed: status !== '' && status !== '1',
      info: info && info !== 'OK' ? info : '',
    }
  }
  return { items }
}

/** 解析高德地理编码结果（geocode / reverseGeocode）中的地址与坐标 */
function parseAmapGeocodes(payload) {
  const obj = tryParseJson(payload)
  if (!obj) {
    return null
  }
  // geocode 返回 geocodes，reverseGeocode 返回 regeocodes，字段结构一致
  const list = Array.isArray(obj.geocodes)
    ? obj.geocodes
    : (Array.isArray(obj.regeocodes) ? obj.regeocodes : null)
  if (!list) {
    return null
  }
  const items = list
    .map((geo) => ({
      address: typeof geo.formatted_address === 'string' ? geo.formatted_address : '',
      location: typeof geo.location === 'string' ? geo.location : '',
      level: typeof geo.level === 'string' ? geo.level : '',
    }))
    .filter((geo) => geo.address || geo.location)
  if (!items.length) {
    const status = typeof obj.status === 'string' ? obj.status : ''
    const info = typeof obj.info === 'string' ? obj.info : ''
    return {
      empty: true,
      failed: status !== '' && status !== '1',
      info: info && info !== 'OK' ? info : '',
    }
  }
  return { items }
}

/** 解析图片搜索结果（image search MCP）：[{ title, imageUrl, thumbnailUrl, sourceUrl }] */
function parseImageResults(payload) {
  const arr = tryParseJson(payload)
  if (!Array.isArray(arr) || !arr.length) {
    return null
  }
  const isHttpUrl = (value) => typeof value === 'string' && /^https?:\/\//i.test(value)
  const items = arr
    .map((item) => {
      if (!item || typeof item !== 'object' || !isHttpUrl(item.imageUrl)) {
        return null
      }
      return {
        title: typeof item.title === 'string' ? item.title : '',
        imageUrl: item.imageUrl,
        thumbnailUrl: isHttpUrl(item.thumbnailUrl) ? item.thumbnailUrl : item.imageUrl,
        sourceUrl: isHttpUrl(item.sourceUrl) ? item.sourceUrl : '',
      }
    })
    .filter(Boolean)
  return items.length ? items : null
}

/** 缩略图加载失败时回退到原图，仍失败则隐藏图片，避免出现破图图标 */
function handleThumbError(event, fallbackUrl) {
  const img = event.target
  if (!img) {
    return
  }
  if (!img.dataset.fallback && fallbackUrl) {
    img.dataset.fallback = '1'
    img.src = fallbackUrl
    return
  }
  img.style.display = 'none'
}

/** 按工具名分发解析：searchWeb -> 搜索结果卡片；scrapeWebPage -> 网页卡片；高德 -> 地点/地址卡片；图片搜索 -> 缩略图；其余 -> 纯文本 */
function buildToolBlock(step, tool, rawPayload) {
  const payload = decodeToolPayload(rawPayload)
  const lower = tool.toLowerCase()
  if (lower === 'searchweb') {
    const items = parseSearchResults(payload)
    if (items) {
      return { type: 'search', step, tool, items }
    }
  }
  if (lower === 'scrapewebpage') {
    const page = parseWebPage(payload)
    if (page) {
      return { type: 'webpage', step, tool, ...page }
    }
  }
  // 高德 MCP：周边搜索 / 地理编码结果用卡片展示，避免直接糊一大段 JSON
  if (lower.includes('poisearch')) {
    const pois = parseAmapPois(payload)
    if (pois?.items) {
      return { type: 'amap-poi', step, tool, items: pois.items }
    }
    if (pois?.empty) {
      return { type: 'amap-empty', step, tool, label: '周边地点', info: pois.info, failed: pois.failed }
    }
  }
  if (lower.includes('geocode')) {
    const geos = parseAmapGeocodes(payload)
    if (geos?.items) {
      return { type: 'amap-geo', step, tool, items: geos.items }
    }
    if (geos?.empty) {
      return { type: 'amap-empty', step, tool, label: '地址解析', info: geos.info, failed: geos.failed }
    }
  }
  // 图片搜索 MCP：渲染缩略图网格，避免展示一长串图片 URL
  if (lower.includes('searchimage')) {
    const items = parseImageResults(payload)
    if (items) {
      return { type: 'image-results', step, tool, items }
    }
  }
  return { type: 'tool', step, tool, text: unescapeNewlines(payload) }
}


/**
 * 解析 searchWeb 结果：多个 JSON 对象以逗号连接（工具返回未包数组的 {...},{...}）
 * 提取 title / link / displayed_link / snippet / snippet_highlighted_words 关键字段
 */
function parseSearchResults(payload) {
  let jsonText = payload.trim()
  if (!jsonText.startsWith('[')) {
    jsonText = `[${jsonText}]`
  }
  try {
    const arr = JSON.parse(jsonText)
    if (!Array.isArray(arr)) {
      return null
    }
    const items = arr
      .map((it) => {
        const rawLink = typeof it.link === 'string' ? it.link : ''
        return {
          title: typeof it.title === 'string' ? it.title : '',
          link: /^https?:\/\//i.test(rawLink) ? rawLink : '',
          source: typeof it.displayed_link === 'string' ? it.displayed_link : '',
          snippet: typeof it.snippet === 'string' ? it.snippet : '',
          highlights: Array.isArray(it.snippet_highlighted_words) ? it.snippet_highlighted_words : [],
        }
      })
      .filter((it) => it.title || it.link || it.snippet)
    return items.length ? items : null
  } catch (error) {
    // 打字机过程中 JSON 尚不完整，或返回异常文本时走纯文本兜底
    return null
  }
}

/** 解析 scrapeWebPage 结果：提取网页地址 / 标题 / 纯文本摘要 */
function parseWebPage(payload) {
  const isHtml = /<html[\s>]/i.test(payload) || /<!doctype html/i.test(payload)
  if (!isHtml) {
    return null
  }
  // 地址优先取后端返回的 [网页地址] 头部行；历史消息从 HTML 里兜底提取
  const urlMatch =
    payload.match(/^\s*\[网页地址\]\s*(\S+)/m) ||
    payload.match(/<meta[^>]+property=["']og:url["'][^>]+content=["']([^"']+)["']/i) ||
    payload.match(/<link[^>]+rel=["']canonical["'][^>]+href=["']([^"']+)["']/i) ||
    payload.match(/(https?:\/\/[^\s"'<>()\\]+)/)
  const titleMatch = payload.match(/^\s*\[网页标题\]\s*(.+)/m) || payload.match(/<title>([^<]*)<\/title>/i)
  // 摘要前先剔除元信息行，避免预览里混入地址/标题头部
  const body = payload.replace(/^\s*\[(网页地址|网页标题)\][^\n]*$/gm, '').trim()
  return {
    url: urlMatch ? urlMatch[1] : '',
    title: titleMatch ? titleMatch[1].trim() : '',
    excerpt: htmlToExcerpt(body, 300),
  }
}

/** 去掉 HTML 标签和脚本样式，生成一段纯文本预览 */
function htmlToExcerpt(html, maxLen) {
  const text = html
    .replace(/<script[\s\S]*?<\/script>/gi, ' ')
    .replace(/<style[\s\S]*?<\/style>/gi, ' ')
    .replace(/<!--[\s\S]*?-->/g, ' ')
    .replace(/<[^>]+>/g, ' ')
    .replace(/&nbsp;/gi, ' ')
    .replace(/&amp;/gi, '&')
    .replace(/&lt;/gi, '<')
    .replace(/&gt;/gi, '>')
    .replace(/&quot;/gi, '"')
    .replace(/\s+/g, ' ')
    .trim()
  return text.length > maxLen ? `${text.slice(0, maxLen)}…` : text
}

// 离开页面时同步剩余消息，并清理 SSE 连接和打字机定时器
onBeforeUnmount(() => {
  if (currentEventSource) {
    currentEventSource.close()
    currentEventSource = null
  }
  if (typeTimer) {
    clearInterval(typeTimer)
    typeTimer = null
  }
  syncMessages()
})
</script>

<template>
  <div class="chat-page" :class="`theme-${theme}`">
    <div class="shell">
      <!-- 顶部通栏（Manus 主题：品牌区放顶部） -->
      <header v-if="!isLoveTheme" class="top-header">
        <div class="brand">
          <div class="brand-logo">
            <AppIcon type="bot" :size="22" />
          </div>
          <div class="brand-text">
            <h1>{{ title }}</h1>
            <p>{{ subtitle }}</p>
          </div>
        </div>
        <div class="header-actions">
          <router-link class="home-btn" to="/" aria-label="返回主页">
            <AppIcon type="home" :size="18" />
          </router-link>
          <button class="ghost-btn" type="button" @click="handleNewSession">新建对话</button>
        </div>
      </header>

      <div class="shell-body">
        <!-- 左侧边栏：新建会话 + 历史会话列表 -->
        <aside class="sidebar">
          <div v-if="isLoveTheme" class="brand">
            <div class="brand-logo">
              <img v-if="loveAiAvatar" class="role-avatar-img" :src="loveAiAvatar" alt="张知安" />
              <AppIcon v-else type="heart" :size="24" />
            </div>
            <div class="brand-text">
              <h1>{{ title }}</h1>
              <p>{{ subtitle }}</p>
            </div>
          </div>

          <button class="new-session-btn" type="button" @click="handleNewSession">
            ＋ {{ isLoveTheme ? '开始一段新对话' : '新建会话' }}
          </button>

          <div class="history-label">{{ isLoveTheme ? '最近倾诉' : '历史会话' }}</div>

          <ul class="history-list">
            <li
              v-for="session in sessions"
              :key="session.id"
              :class="{ active: session.id === activeId }"
              @click="handleSwitchSession(session.id)"
            >
              <span class="history-title">{{ session.title }}</span>
              <span class="history-meta">{{ session.time }}</span>
              <!-- 右上角删除按钮：hover 显示，点击不触发会话切换 -->
              <button
                class="session-delete"
                type="button"
                title="删除会话"
                aria-label="删除会话"
                @click.stop="confirmDeleteSession(session)"
              >
                ×
              </button>
            </li>
          </ul>

          <!-- 恋爱主题：治愈系氛围引言（固定在返回主页上方） -->
          <div v-if="isLoveTheme" class="mood-quote">
            <span class="mood-star" aria-hidden="true">✦</span>
            <p class="mood-line">答应我，别再画地为牢了好吗</p>
            <p class="mood-sub">来我怀里，给你拥抱 —— 走出门去，看看星星</p>
            <p class="mood-src">陈璎璨 ·《去看看星星好不好》</p>
          </div>

          <router-link class="home-link" to="/">🏠 返回主页</router-link>
        </aside>

        <!-- 右侧主区域 -->
        <main class="main">
          <!-- 会话标题栏（love 主题：当前会话标题 + 重新开始） -->
          <header v-if="isLoveTheme" class="main-header">
            <div class="main-header-title">
              <h2>{{ activeSessionTitle }}</h2>
              <p v-if="tagline">{{ tagline }}</p>
            </div>
            <div class="header-actions">
              <router-link class="home-btn" to="/" aria-label="返回主页">
                <AppIcon type="home" :size="18" />
              </router-link>
              <button class="ghost-btn" type="button" @click="handleNewSession">重新开始</button>
            </div>
          </header>

          <!-- 聊天记录：用户在右，AI 在左 -->
          <section ref="messageListRef" class="chat-messages">
            <div v-for="(msg, index) in messages" :key="index" class="message-row" :class="msg.role">
              <div class="avatar" :class="msg.role">
                <!-- 恋爱主题使用角色头像（AI=女生张知安，用户=男生）；未配置图片时回退到图标/文字 -->
                <img
                  v-if="isLoveTheme && (msg.role === 'ai' ? loveAiAvatar : loveUserAvatar)"
                  class="role-avatar-img"
                  :src="msg.role === 'ai' ? loveAiAvatar : loveUserAvatar"
                  :alt="msg.role === 'ai' ? '张知安' : '你'"
                />
                <AppIcon v-else-if="msg.role === 'ai'" :type="isLoveTheme ? 'heart' : 'bot'" :size="20" />
                <template v-else>你</template>
              </div>
              <div class="msg-col">
                <div class="bubble" :class="{ error: msg.error }">
                  <!-- 完成且可解析：工具结果渲染为结构化富文本（搜索卡片 / 网页卡片） -->
                  <div
                    v-if="msg.role === 'ai' && !msg.loading && !msg.error && parseBlocks(msg.content)"
                    class="bubble-text rich-text"
                  >
                    <template v-for="(block, bi) in parseBlocks(msg.content)" :key="bi">
                      <div v-if="block.type === 'text'" class="seg-text">{{ block.text }}</div>

                      <!-- searchWeb：搜索结果卡片，多条之间间隔一行 -->
                      <div v-else-if="block.type === 'search'" class="tool-block">
                        <div class="tool-title">Step {{ block.step }} · 🔍 工具 {{ block.tool }} · 联网搜索结果</div>
                        <div v-for="(item, ii) in block.items" :key="ii" class="search-item">
                          <a
                            v-if="item.link"
                            class="search-title"
                            :href="item.link"
                            target="_blank"
                            rel="noopener noreferrer"
                          >{{ item.title || item.link }}</a>
                          <span v-else class="search-title">{{ item.title }}</span>
                          <a
                            v-if="item.source"
                            class="search-source"
                            :href="item.link"
                            target="_blank"
                            rel="noopener noreferrer"
                          >{{ item.source }}</a>
                          <p v-if="item.snippet" class="search-field">
                            <span class="field-label">摘要：</span>{{ item.snippet }}
                          </p>
                          <p v-if="item.highlights.length" class="search-field">
                            <span class="field-label">高亮关键词：</span>{{ item.highlights.join('、') }}
                          </p>
                        </div>
                      </div>

                      <!-- scrapeWebPage：网页卡片，点击地址新窗口打开 -->
                      <div v-else-if="block.type === 'webpage'" class="tool-block">
                        <div class="tool-title">Step {{ block.step }} · 🌐 工具 {{ block.tool }} · 网页内容</div>
                        <p class="webpage-line">
                          <span class="field-label">网页标题：</span>{{ block.title || '（未识别）' }}
                        </p>
                        <p class="webpage-line">
                          <span class="field-label">网页地址：</span>
                          <a
                            v-if="block.url"
                            :href="block.url"
                            target="_blank"
                            rel="noopener noreferrer"
                          >点击打开网页 ↗</a>
                          <span v-else>（未识别）</span>
                        </p>
                        <p class="webpage-excerpt">{{ block.excerpt }}</p>
                      </div>

                      <!-- 高德周边搜索：地点卡片（名称 / 距离 / 地址 / 类型） -->
                      <div v-else-if="block.type === 'amap-poi'" class="tool-block">
                        <div class="tool-title">Step {{ block.step }} · 📍 工具 {{ block.tool }} · 周边地点</div>
                        <div v-for="(poi, pi) in block.items" :key="pi" class="poi-item">
                          <div class="poi-name">
                            {{ poi.name }}
                            <span v-if="poi.distance" class="poi-distance">{{ poi.distance }}</span>
                          </div>
                          <div v-if="poi.address" class="poi-line">地址：{{ poi.address }}</div>
                          <div v-if="poi.type" class="poi-line">类型：{{ poi.type }}</div>
                        </div>
                      </div>

                      <!-- 高德地理编码：地址 / 坐标卡片 -->
                      <div v-else-if="block.type === 'amap-geo'" class="tool-block">
                        <div class="tool-title">Step {{ block.step }} · 📍 工具 {{ block.tool }} · 地址解析</div>
                        <div v-for="(geo, gi) in block.items" :key="gi" class="poi-item">
                          <div class="poi-name">{{ geo.address || '（未识别地址）' }}</div>
                          <div v-if="geo.location" class="poi-line">坐标：{{ geo.location }}</div>
                          <div v-if="geo.level" class="poi-line">匹配级别：{{ geo.level }}</div>
                        </div>
                      </div>

                      <!-- 高德搜索无结果 / 失败：给出明确提示，而不是展示原始 JSON -->
                      <div v-else-if="block.type === 'amap-empty'" class="tool-block">
                        <div class="tool-title">Step {{ block.step }} · 📍 工具 {{ block.tool }} · {{ block.label }}</div>
                        <div class="tool-empty">
                          {{ block.failed
                            ? `查询失败${block.info ? `：${block.info}` : ''}`
                            : '未查询到结果。可以尝试更换关键词、调整坐标或扩大搜索半径。' }}
                        </div>
                      </div>

                      <!-- 图片搜索：缩略图网格 -->
                      <div v-else-if="block.type === 'image-results'" class="tool-block">
                        <div class="tool-title">Step {{ block.step }} · 🖼️ 工具 {{ block.tool }} · 网络图片</div>
                        <div class="image-grid">
                          <a
                            v-for="(img, ii) in block.items"
                            :key="ii"
                            class="image-card"
                            :href="img.sourceUrl || img.imageUrl"
                            target="_blank"
                            rel="noopener noreferrer"
                            :title="img.title || '查看原图'"
                          >
                            <img
                              :src="img.thumbnailUrl"
                              :alt="img.title"
                              loading="lazy"
                              referrerpolicy="no-referrer"
                              @error="handleThumbError($event, img.imageUrl)"
                            />
                            <span v-if="img.title" class="image-title">{{ img.title }}</span>
                          </a>
                        </div>
                      </div>

                      <!-- 其他工具：纯文本展示 -->
                      <div v-else class="tool-block">
                        <div class="tool-title">Step {{ block.step }} · 🛠️ 工具 {{ block.tool }} 返回的结果</div>
                        <div class="seg-text">{{ block.text }}</div>
                      </div>
                    </template>
                  </div>
                  <!-- 其余情况：纯文本（流式输出中 / 用户消息 / 错误提示），\n 统一转为真实换行 -->
                  <div v-else class="bubble-text">{{ displayText(msg.content) }}</div>
                  <!-- AI 正在输出时的打字动画 -->
                  <div v-if="msg.loading && !msg.content" class="typing">
                    <i></i><i></i><i></i>
                  </div>
                </div>
                <div class="msg-time">{{ msg.time }}</div>
              </div>
            </div>
          </section>
        </main>
      </div>

      <!-- 底部输入区：Manus 通栏；love 通过缩进只覆盖聊天列 -->
      <footer class="input-area">
        <!-- 快捷提问 -->
        <div v-if="!isStreaming && quickPrompts.length" class="chips">
          <button v-for="prompt in quickPrompts" :key="prompt" type="button" @click="handleQuickPrompt(prompt)">
            {{ prompt }}
          </button>
        </div>

        <div class="input-bar">
          <textarea
            ref="inputRef"
            v-model="userInput"
            class="chat-input"
            rows="1"
            :placeholder="inputPlaceholder"
            @keydown.enter.exact.prevent="handleSend"
            @input="resizeInput"
          ></textarea>
          <button v-if="isStreaming" class="send-btn stop" type="button" @click="handleStop">停止</button>
          <button v-else class="send-btn" type="button" :disabled="!userInput.trim()" @click="handleSend">
            发送
          </button>
        </div>
      </footer>
    </div>

    <!-- 删除会话确认弹窗 -->
    <div v-if="deleteTarget" class="modal-mask" @click.self="deleteTarget = null">
      <div class="modal-card">
        <p class="modal-title">删除会话</p>
        <p class="modal-text">
          确定要删除「{{ deleteTarget.title }}」吗？<br />
          该会话的全部聊天记录将从数据库中删除，且无法恢复。
        </p>
        <div class="modal-actions">
          <button class="modal-btn cancel" type="button" @click="deleteTarget = null">取消</button>
          <button class="modal-btn danger" type="button" @click="handleDeleteSession">删除</button>
        </div>
      </div>
    </div>
  </div>
</template>

<style scoped>
.chat-page {
  --sidebar-w: 272px;
  padding: 24px;
  display: flex;
}

/* ---------- 主题变量 ---------- */
.theme-manus.chat-page {
  background: #eef1f6;
  --page-accent: #4d7cfe;
  --accent-grad: linear-gradient(135deg, #4d7cfe 0%, #2bb3ff 100%);
  --user-bubble-bg: linear-gradient(135deg, #4d7cfe 0%, #2bb3ff 100%);
  --user-bubble-color: #fff;
  --sidebar-bg: #fafbfd;
  --active-item-bg: linear-gradient(90deg, #eaf1ff 0%, #e6f4ff 100%);
  --ghost-border: #d7dce6;
  --ghost-color: #4b5563;
  --chip-border: #dfe3ec;
  --chip-color: #5a6270;
  --input-border: #e2e6ee;
  --divider: #eef0f4;
}

.theme-love.chat-page {
  background: linear-gradient(135deg, #ffe9ee 0%, #fff3e9 100%);
  --page-accent: #f26d7e;
  --accent-grad: linear-gradient(135deg, #f97362 0%, #f7a76c 100%);
  --user-bubble-bg: #fdf0dd;
  --user-bubble-color: #6b4a3f;
  --sidebar-bg: #fdf1f4;
  --active-item-bg: #fff0f3;
  --ghost-border: #f3b7c5;
  --ghost-color: #d95d75;
  --chip-border: #f6c9d4;
  --chip-color: #d95d75;
  --input-border: #f6d3da;
  --divider: #f9e8ec;
}

/* ---------- 恋爱主题：氛围引言（侧边栏底部 · 返回主页上方） ---------- */
.mood-quote {
  /* 顶住侧边栏底部，与「返回主页」组成固定组合 */
  margin-top: auto;
  padding: 12px 8px 10px;
  text-align: center;
  /* 无边框、背景与侧边栏同色，融为一体 */
  background: transparent;
}

.mood-star {
  display: inline-block;
  font-size: 13px;
  color: #f5a69b;
  text-shadow: 0 0 10px rgba(247, 167, 108, 0.55);
  animation: mood-twinkle 2.4s ease-in-out infinite;
}

.mood-line {
  margin: 5px 0 0;
  font-size: 14px;
  font-weight: 600;
  letter-spacing: 0.5px;
  color: #b5485d;
}

.mood-line::before,
.mood-line::after {
  color: rgba(242, 109, 126, 0.4);
  font-weight: 400;
}

.mood-line::before {
  content: '「';
}

.mood-line::after {
  content: '」';
}

.mood-sub {
  margin: 7px 0 0;
  font-size: 11.5px;
  letter-spacing: 0.5px;
  color: #c98995;
}

.mood-src {
  margin: 8px 0 0;
  font-size: 10px;
  letter-spacing: 0.5px;
  color: #dfa9b6;
}

@keyframes mood-twinkle {
  0%,
  100% {
    opacity: 0.55;
    transform: scale(0.9);
  }
  50% {
    opacity: 1;
    transform: scale(1.12);
  }
}

/* ---------- 外壳卡片 ---------- */
.shell {
  flex: 1;
  max-width: 1180px;
  /* 高度 = 视口 - 全局页脚 - 上下内边距，保证页脚可见且聊天区内部滚动 */
  height: calc(100vh - var(--footer-height) - 48px);
  min-height: 420px;
  margin: 0 auto;
  display: flex;
  flex-direction: column;
  background: #fff;
  border-radius: 24px;
  box-shadow: 0 24px 60px rgba(31, 41, 55, 0.1);
  overflow: hidden;
}

.shell-body {
  flex: 1;
  display: flex;
  min-height: 0;
}

/* ---------- 品牌区 ---------- */
.top-header {
  display: flex;
  align-items: center;
  justify-content: space-between;
  padding: 16px 24px;
  border-bottom: 1px solid var(--divider);
  flex-shrink: 0;
}

.brand {
  display: flex;
  align-items: center;
  gap: 12px;
  min-width: 0;
}

.brand-logo {
  width: 46px;
  height: 46px;
  border-radius: 50%;
  display: flex;
  align-items: center;
  justify-content: center;
  color: #fff;
  background: var(--accent-grad);
  flex-shrink: 0;
  user-select: none;
}

.brand-text h1 {
  font-size: 18px;
  line-height: 1.3;
}

.brand-text p {
  font-size: 12px;
  color: #6b7280;
  margin-top: 2px;
}

/* ---------- 侧边栏 ---------- */
.sidebar {
  width: var(--sidebar-w);
  flex-shrink: 0;
  display: flex;
  flex-direction: column;
  gap: 14px;
  padding: 20px 16px 14px;
  background: var(--sidebar-bg);
  border-right: 1px solid var(--divider);
  /* 历史会话的滚动由 .history-list 内部处理，避免整栏一起滚 */
  overflow: hidden;
}

.theme-love .sidebar {
  gap: 16px;
}

.new-session-btn {
  width: 100%;
  padding: 12px;
  font-size: 14px;
  border-radius: 12px;
  background: transparent;
  transition: all 0.2s;
}

.theme-manus .new-session-btn {
  border: 1.5px dashed #c8d2e0;
  color: #5a6270;
}

.theme-manus .new-session-btn:hover {
  border-color: var(--page-accent);
  color: var(--page-accent);
  background: #f3f7ff;
}

.theme-love .new-session-btn {
  border: 1px solid #f3b7c5;
  color: var(--ghost-color);
  border-radius: 999px;
  background: #fff;
}

.theme-love .new-session-btn:hover {
  border-color: var(--page-accent);
  background: var(--active-item-bg);
}

.history-label {
  font-size: 12px;
  color: #646a75;
  padding: 0 4px;
}

.history-list {
  list-style: none;
  display: flex;
  flex-direction: column;
  gap: 10px;
  /* 历史会话过多时仅列表内部滚动，品牌区 / 返回主页保持固定 */
  flex: 1 1 auto;
  min-height: 0;
  overflow-y: auto;
  scrollbar-width: thin;
  scrollbar-color: rgba(0, 0, 0, 0.14) transparent;
}

.history-list::-webkit-scrollbar {
  width: 6px;
}

.history-list::-webkit-scrollbar-track {
  background: transparent;
}

.history-list::-webkit-scrollbar-thumb {
  border-radius: 3px;
  background: rgba(0, 0, 0, 0.12);
}

.history-list::-webkit-scrollbar-thumb:hover {
  background: rgba(0, 0, 0, 0.2);
}

.history-list li {
  position: relative;
  padding: 12px 30px 12px 14px;
  border-radius: 12px;
  cursor: pointer;
  transition: all 0.2s;
}

/* 右上角删除按钮：默认隐藏，hover 会话条目时显现 */
.session-delete {
  position: absolute;
  top: 6px;
  right: 6px;
  width: 20px;
  height: 20px;
  display: flex;
  align-items: center;
  justify-content: center;
  border: none;
  border-radius: 50%;
  font-size: 14px;
  line-height: 1;
  color: #9aa1ac;
  background: transparent;
  opacity: 0;
  cursor: pointer;
  transition: all 0.15s;
}

.history-list li:hover .session-delete,
.session-delete:focus-visible {
  opacity: 1;
}

.session-delete:hover {
  color: #fff;
  background: #e5484d;
}

.theme-manus .history-list li:hover {
  background: #f0f4fa;
}

.theme-manus .history-list li.active {
  background: var(--active-item-bg);
}

.theme-love .history-list li {
  background: #fff;
  border: 1px solid transparent;
  border-radius: 14px;
  box-shadow: 0 4px 14px rgba(224, 138, 158, 0.1);
}

.theme-love .history-list li.active {
  border-color: #f3aebd;
  background: var(--active-item-bg);
}

.history-title {
  display: block;
  font-size: 14px;
  color: #2b3240;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.history-list li.active .history-title {
  color: var(--page-accent);
  font-weight: 600;
}

.history-meta {
  display: block;
  margin-top: 4px;
  font-size: 12px;
  color: #646a75;
}

.home-link {
  margin-top: auto;
  text-align: center;
  padding: 10px;
  border-radius: 10px;
  font-size: 13px;
  color: #6b7280;
  transition: all 0.2s;
}

.home-link:hover {
  color: var(--page-accent);
  background: var(--active-item-bg);
}

/* ---------- 主区域 ---------- */
.main {
  flex: 1;
  display: flex;
  flex-direction: column;
  min-width: 0;
}

.main-header {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 16px;
  padding: 18px 26px;
  border-bottom: 1px solid var(--divider);
  flex-shrink: 0;
}

.main-header-title h2 {
  font-size: 17px;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.main-header-title p {
  font-size: 12px;
  color: #9aa0ad;
  margin-top: 2px;
}

.ghost-btn {
  padding: 10px 22px;
  border-radius: 999px;
  font-size: 14px;
  background: #fff;
  border: 1px solid var(--ghost-border);
  color: var(--ghost-color);
  flex-shrink: 0;
  transition: all 0.2s;
}

.ghost-btn:hover {
  border-color: var(--page-accent);
  color: var(--page-accent);
}

/* ---------- 聊天记录 ---------- */
.chat-messages {
  flex: 1;
  overflow-y: auto;
  padding: 28px 30px 16px;
}

.message-row {
  display: flex;
  align-items: flex-start;
  gap: 14px;
  margin-bottom: 22px;
}

.message-row.user {
  flex-direction: row-reverse;
}

.avatar {
  width: 44px;
  height: 44px;
  border-radius: 50%;
  display: flex;
  align-items: center;
  justify-content: center;
  font-weight: 700;
  flex-shrink: 0;
  user-select: none;
}

.avatar.ai {
  background: var(--accent-grad);
  color: #fff;
}

.avatar.user {
  background: #eef1f6;
  color: var(--page-accent);
  font-size: 13px;
}

/* 角色头像图（恋爱主题的 AI/用户人物形象）：圆形裁剪、填满头像容器 */
.role-avatar-img {
  width: 100%;
  height: 100%;
  border-radius: 50%;
  object-fit: cover;
  display: block;
}

.theme-love .role-avatar-img {
  /* 温柔风：细边光圈，突出人物头像 */
  box-shadow: 0 0 0 2px #fff, 0 2px 8px rgba(242, 109, 126, 0.25);
}

.theme-love .avatar.user {
  background: #ffe3e0;
  color: #e0646d;
}

.msg-col {
  max-width: 76%;
  min-width: 0;
}

.message-row.user .msg-col {
  display: flex;
  flex-direction: column;
  align-items: flex-end;
}

.bubble {
  padding: 13px 18px;
  border-radius: 16px;
  background: #fff;
  border-top-left-radius: 4px;
  box-shadow: 0 4px 16px rgba(31, 41, 55, 0.06);
}

.message-row.user .bubble {
  background: var(--user-bubble-bg);
  color: var(--user-bubble-color);
  border-top-left-radius: 16px;
  border-top-right-radius: 4px;
}

.bubble.error {
  background: #fef2f2;
  color: #b91c1c;
}

.bubble-text {
  font-size: 15px;
  line-height: 1.75;
  /* AI 与用户的文字统一在气泡内左对齐 */
  text-align: left;
  white-space: pre-wrap;
  word-break: break-word;
}

/* ---------- 工具结果富文本（AI 超级智能体步骤日志） ---------- */
.rich-text {
  min-width: 320px;
}

.seg-text {
  white-space: pre-wrap;
  word-break: break-word;
}

.tool-block {
  margin: 8px 0;
}

.tool-title {
  margin-bottom: 10px;
  font-size: 13px;
  font-weight: 600;
  color: var(--page-accent);
}

.field-label {
  color: #8a93a6;
}

/* searchWeb 搜索结果卡片 */
.search-item {
  padding: 10px 12px;
  border: 1px solid var(--input-border);
  border-radius: 10px;
}

/* 多条结果之间间隔一行 */
.search-item + .search-item {
  margin-top: 16px;
}

.search-title {
  display: block;
  font-size: 14px;
  font-weight: 600;
  line-height: 1.5;
  color: var(--page-accent);
  text-decoration: none;
  word-break: break-all;
}

a.search-title:hover {
  text-decoration: underline;
}

.search-source {
  display: block;
  margin-top: 3px;
  font-size: 12px;
  color: #16a34a;
  text-decoration: none;
  word-break: break-all;
}

.search-source:hover {
  text-decoration: underline;
}

.search-field {
  margin: 6px 0 0;
  font-size: 13px;
  line-height: 1.7;
  color: #4b5563;
  white-space: pre-wrap;
  word-break: break-word;
}

/* scrapeWebPage 网页卡片 */
.webpage-line {
  margin: 0 0 6px;
  font-size: 13px;
  line-height: 1.6;
  color: #4b5563;
}

.webpage-line a {
  font-weight: 600;
  color: var(--page-accent);
  text-decoration: none;
  word-break: break-all;
}

.webpage-line a:hover {
  text-decoration: underline;
}

.webpage-excerpt {
  margin: 6px 0 0;
  padding: 8px 10px;
  font-size: 13px;
  line-height: 1.7;
  color: #4b5563;
  background: #f7f8fa;
  border-radius: 8px;
  white-space: pre-wrap;
  word-break: break-word;
}

/* 高德地图：周边地点 / 地址解析卡片 */
.poi-item {
  padding: 10px 12px;
  border: 1px solid var(--input-border);
  border-radius: 10px;
}

.poi-item + .poi-item {
  margin-top: 10px;
}

.poi-name {
  display: flex;
  align-items: center;
  gap: 8px;
  font-size: 14px;
  font-weight: 600;
  line-height: 1.5;
  color: #2b3240;
  word-break: break-word;
}

.poi-distance {
  flex-shrink: 0;
  padding: 1px 8px;
  font-size: 12px;
  font-weight: 500;
  color: var(--page-accent);
  background: var(--active-item-bg);
  border-radius: 999px;
}

.poi-line {
  margin-top: 4px;
  font-size: 13px;
  line-height: 1.6;
  color: #4b5563;
  word-break: break-word;
}

/* 工具查询无结果 / 失败提示 */
.tool-empty {
  padding: 10px 12px;
  font-size: 13px;
  line-height: 1.7;
  color: #6b7280;
  background: #f7f8fa;
  border-radius: 8px;
}

/* 图片搜索结果：缩略图网格 */
.image-grid {
  display: grid;
  grid-template-columns: repeat(auto-fill, minmax(150px, 1fr));
  gap: 10px;
}

.image-card {
  display: flex;
  flex-direction: column;
  overflow: hidden;
  text-decoration: none;
  background: #fff;
  border: 1px solid var(--input-border);
  border-radius: 10px;
  transition: box-shadow 0.2s ease, transform 0.2s ease;
}

.image-card:hover {
  box-shadow: 0 4px 14px rgba(15, 23, 42, 0.12);
  transform: translateY(-1px);
}

.image-card img {
  display: block;
  width: 100%;
  height: 110px;
  object-fit: cover;
  background: #f3f4f6;
}

.image-title {
  display: -webkit-box;
  padding: 6px 8px 8px;
  overflow: hidden;
  font-size: 12px;
  line-height: 1.5;
  color: #4b5563;
  -webkit-line-clamp: 2;
  -webkit-box-orient: vertical;
}

.msg-time {
  margin-top: 6px;
  font-size: 12px;
  color: #6f7680;
}

/* 打字动画 */
.typing {
  display: inline-flex;
  gap: 5px;
  padding: 4px 2px;
}

.typing i {
  width: 7px;
  height: 7px;
  border-radius: 50%;
  background: var(--page-accent);
  opacity: 0.4;
  animation: typing-blink 1.2s infinite ease-in-out;
}

.typing i:nth-child(2) {
  animation-delay: 0.2s;
}

.typing i:nth-child(3) {
  animation-delay: 0.4s;
}

@keyframes typing-blink {
  0%,
  80%,
  100% {
    opacity: 0.25;
    transform: translateY(0);
  }
  40% {
    opacity: 1;
    transform: translateY(-3px);
  }
}

/* ---------- 底部输入区 ---------- */
.input-area {
  border-top: 1px solid var(--divider);
  padding: 14px 26px 20px;
  background: #fff;
  flex-shrink: 0;
}

/* love 主题：输入区定位交给网格布局（桌面端），移动端通栏 */
@media (max-width: 768px) {
  .theme-love .input-area {
    margin-left: 0;
  }
}

/* love 主题：改为两列网格布局——左列侧边栏贯通卡片底部（与输入区并排），
   右列为聊天 + 输入区。shell-body 降级为透明容器（display: contents），
   其子元素直接参与网格定位 */
@media (min-width: 769px) {
  .theme-love .shell {
    display: grid;
    grid-template-columns: var(--sidebar-w) minmax(0, 1fr);
    grid-template-rows: minmax(0, 1fr) auto;
    grid-template-areas:
      'sidebar main'
      'sidebar input';
  }

  .theme-love .shell-body {
    display: contents;
  }

  .theme-love .sidebar {
    grid-area: sidebar;
    /* 底部留白与输入区的下内边距（20px）一致，保证「返回主页」与输入框底部平齐 */
    padding-bottom: 20px;
  }

  .theme-love .main {
    grid-area: main;
  }

  .theme-love .input-area {
    grid-area: input;
  }

  /* 引言的 margin-top: auto 负责把「引言 + 返回主页」顶到侧边栏底部 */
  .theme-love .home-link {
    margin-top: 6px;
  }
}

.chips {
  display: flex;
  flex-wrap: wrap;
  gap: 10px;
  margin-bottom: 12px;
}

.chips button {
  padding: 8px 16px;
  border-radius: 999px;
  font-size: 13px;
  background: #fff;
  border: 1px solid var(--chip-border);
  color: var(--chip-color);
  transition: all 0.2s;
}

.chips button:hover {
  border-color: var(--page-accent);
  color: var(--page-accent);
}

.input-bar {
  display: flex;
  align-items: flex-end;
  gap: 14px;
  padding: 10px 10px 10px 22px;
  border: 1px solid var(--input-border);
  border-radius: 20px;
  background: #fff;
  box-shadow: 0 8px 24px rgba(31, 41, 55, 0.05);
  transition: border-color 0.2s, box-shadow 0.2s;
}

.input-bar:focus-within {
  border-color: var(--page-accent);
  box-shadow: 0 8px 24px rgba(77, 124, 254, 0.14);
}

.chat-input {
  flex: 1;
  border: none;
  outline: none;
  resize: none;
  font-family: inherit;
  font-size: 15px;
  line-height: 1.6;
  color: #2b3240;
  min-height: 26px;
  max-height: 160px;
  background: transparent;
}

.chat-input::placeholder {
  color: #8a93a6;
}

.send-btn {
  padding: 13px 32px;
  border-radius: 16px;
  font-size: 15px;
  color: #fff;
  background: var(--accent-grad);
  transition: opacity 0.2s;
  flex-shrink: 0;
}

.send-btn:hover:not(:disabled) {
  opacity: 0.88;
}

.send-btn:disabled {
  cursor: not-allowed;
  opacity: 0.45;
}

.send-btn.stop {
  background: linear-gradient(135deg, #ff9d6b 0%, #ff6b6b 100%);
}

/* ---------- 顶部/会话标题栏右侧操作区 ---------- */
.header-actions {
  display: flex;
  align-items: center;
  gap: 10px;
  flex-shrink: 0;
}

/* 返回主页按钮：桌面端侧边栏已有入口，默认隐藏；小屏侧边栏隐藏时展示 */
.home-btn {
  display: none;
  width: 40px;
  height: 40px;
  border-radius: 50%;
  align-items: center;
  justify-content: center;
  border: 1px solid var(--ghost-border);
  color: var(--ghost-color);
  background: #fff;
  transition: all 0.2s;
  flex-shrink: 0;
}

.home-btn:hover {
  border-color: var(--page-accent);
  color: var(--page-accent);
}

/* ---------- 删除会话确认弹窗 ---------- */
.modal-mask {
  position: fixed;
  inset: 0;
  z-index: 60;
  display: flex;
  align-items: center;
  justify-content: center;
  background: rgba(30, 32, 38, 0.45);
  backdrop-filter: blur(2px);
}

.modal-card {
  width: min(360px, calc(100vw - 48px));
  padding: 22px 24px 18px;
  border-radius: 16px;
  background: #fff;
  box-shadow: 0 24px 60px rgba(0, 0, 0, 0.18);
}

.modal-title {
  margin: 0;
  font-size: 16px;
  font-weight: 600;
  color: #2b3240;
}

.modal-text {
  margin: 10px 0 0;
  font-size: 13.5px;
  line-height: 1.7;
  color: #5a6270;
}

.modal-actions {
  display: flex;
  justify-content: flex-end;
  gap: 10px;
  margin-top: 20px;
}

.modal-btn {
  padding: 8px 18px;
  border-radius: 10px;
  font-size: 13.5px;
  cursor: pointer;
  transition: all 0.2s;
}

.modal-btn.cancel {
  border: 1px solid #dde2ea;
  color: #5a6270;
  background: #fff;
}

.modal-btn.cancel:hover {
  border-color: var(--page-accent);
  color: var(--page-accent);
}

.modal-btn.danger {
  border: none;
  color: #fff;
  background: #e5484d;
}

.modal-btn.danger:hover {
  background: #d63b40;
}

/* ---------- 小屏适配 ---------- */
@media (max-width: 1024px) {
  /* 平板：收窄侧边栏 */
  .chat-page {
    --sidebar-w: 224px;
  }

  .sidebar {
    padding: 16px 12px 12px;
  }

  .msg-col {
    max-width: 82%;
  }
}

@media (max-width: 768px) {
  /* 手机/小平板：隐藏侧边栏，会话操作走顶部按钮 */
  .sidebar {
    display: none;
  }

  .home-btn {
    display: flex;
  }

  .msg-col {
    max-width: 88%;
  }
}

@media (max-width: 640px) {
  .chat-page {
    padding: 12px;
  }

  .shell {
    height: calc(100vh - var(--footer-height-mobile) - 24px);
    min-height: 380px;
    border-radius: 16px;
  }

  .top-header,
  .main-header {
    padding: 12px 16px;
  }

  .brand-text p {
    display: none;
  }

  .ghost-btn {
    padding: 8px 16px;
    font-size: 13px;
  }

  .avatar {
    width: 36px;
    height: 36px;
  }

  .chat-messages {
    padding: 18px 14px 10px;
  }

  .message-row {
    gap: 10px;
    margin-bottom: 18px;
  }

  .bubble {
    padding: 11px 14px;
  }

  .bubble-text {
    font-size: 14px;
  }

  .input-area {
    padding: 10px 14px 14px;
  }

  /* 快捷提问横向滑动 */
  .chips {
    flex-wrap: nowrap;
    overflow-x: auto;
    padding-bottom: 4px;
    scrollbar-width: none;
  }

  .chips::-webkit-scrollbar {
    display: none;
  }

  .chips button {
    flex-shrink: 0;
  }

  .input-bar {
    padding: 8px 8px 8px 16px;
    border-radius: 16px;
  }

  .send-btn {
    padding: 11px 22px;
    font-size: 14px;
  }
}
</style>
