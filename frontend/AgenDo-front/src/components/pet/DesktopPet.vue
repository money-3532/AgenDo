<script setup>
import { computed, nextTick, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import * as THREE from 'three'
import { GLTFLoader } from 'three/examples/jsm/loaders/GLTFLoader.js'
import { DRACOLoader } from 'three/examples/jsm/loaders/DRACOLoader.js'
import { useAiStore } from '@/stores/ai'

const PET_URL = `${import.meta.env.BASE_URL}pet/agendo_pet.glb`
const DRACO_URL = `${import.meta.env.BASE_URL}draco/`

/** 桌宠尺寸固定，可在整个视口范围内拖动 */
const PET_HEIGHT = 96
/** 模型正面朝 +Z（面屏/眼睛在 +Z），相机也在 +Z，所以不需要额外旋转 */
const FACE_CAMERA = 0

const stageEl = ref(null)
const hitEl = ref(null)
const showMarks = ref(false)
const marksStyle = ref({})
/** 头顶符号：思考是问号，打瞌睡是 Z */
const marksKind = ref('question')
const markGlyph = computed(() => (marksKind.value === 'zzz' ? 'Z' : '?'))

/** 招手时头顶浮现的欢迎气泡 */
const showBubble = ref(false)
const bubbleText = ref('')
const bubbleStyle = ref({})
const bubbleEl = ref(null)
/** 每次打招呼随机抽一句，避免每次回来都是同一句话 */
const GREETING_LINES = [
  '你好！欢迎回来～',
  '嗨，今天也要加油哦！',
  '我在这儿，随时待命！',
  '回来啦，有什么需要帮忙的吗？',
  '见到你真开心，开始工作吧！',
  '嘿，今天想让我帮你做点什么？',
  '欢迎回来，任务都给你记着呢～',
]
const pickGreeting = () => GREETING_LINES[Math.floor(Math.random() * GREETING_LINES.length)]

/** 站立时主动搭话的话：一半问要不要帮忙，一半鼓励/陪伴，避免一直重复同一句 */
const CHAT_LINES = [
  '需要我帮你做点什么吗？',
  '有什么我能帮忙的，尽管说～',
  '要我帮你整理一下今天的任务吗？',
  '有需要我记录的待办或日程吗？',
  '需要我帮你分析点什么吗？',
  '加油，你一定可以的！',
  '累了就休息一下，我陪着你～',
  '慢慢来，不着急。',
  '记得喝水，照顾好自己哦～',
  '一件一件来，都会完成的！',
  '今天也辛苦了，继续加油～',
  '我在这儿，随时待命。',
  '专注当下，你做得很好。',
]
const pickChat = () => CHAT_LINES[Math.floor(Math.random() * CHAT_LINES.length)]

const clamp = (value, min, max) => Math.min(max, Math.max(min, value))

let renderer = null
let scene = null
let camera = null
let lastFrame = 0
let mixer = null
let petRoot = null
let loader = null
let rafId = 0
let loaded = false
let disposed = false
let resizeObserver = null
let bubbleResizeObserver = null

const actions = {}
let currentAction = null

const viewport = { width: 0, height: 0 }
/** pos 为页面坐标，x 从左算，y 从底部算（脚底位置） */
const pos = { x: 0, y: 0 }
let mode = 'stand'

/** 进入页面先连播两次招手，之后保持站立 */
const GREET_LOOPS = 2

/** 用户 4 分钟没操作鼠标/键盘就进入打瞌睡 */
const IDLE_MIN = 240
const IDLE_MAX = 240
let idleThreshold = IDLE_MIN + Math.random() * (IDLE_MAX - IDLE_MIN)
let lastActivity = 0

/** 站立时每隔一段时间主动搭一句话；打瞌睡 / 思考 / 打招呼时不插话 */
const CHAT_GAP_MIN = 12
const CHAT_GAP_MAX = 25
const CHAT_SHOW = 5
let chatTimer = null
let chatHideTimer = null

/** GLB 里 Doze 的低头幅度只有 30° 左右，96px 高的桌宠在屏上只挪动约 5px，这里把角度补进动作本身 */
const DOZE_EXTRA_PITCH = { chest: 1, neck: 3, head: 6 }

/** 眼睛「闭上」= 熄掉自发光并把基色压暗，0 睁开 1 全闭 */
let eyeTarget = 0
let eyeClose = 0
let eyeMaterial = null
let eyeBaseColor = null
let eyeBaseIntensity = 1
const EYE_DARK = new THREE.Color(0x0b1414)
const EYE_FADE_SPEED = 2.4

let dragging = false
let dragMoved = false
const dragStart = { x: 0, y: 0 }
const dragOffset = { x: 0, y: 0 }

/** 全局活动范围：桌宠可拖到视口任意位置，边缘只留出模型自身尺寸的缓冲，避免被裁 */
const roamArea = () => {
  const halfW = (PET_HEIGHT * 0.62) / 2
  return {
    minX: halfW,
    maxX: Math.max(halfW, viewport.width - halfW),
    minY: 0,
    maxY: Math.max(0, viewport.height - PET_HEIGHT),
  }
}

const clampPos = () => {
  const area = roamArea()
  pos.x = clamp(pos.x, area.minX, area.maxX)
  pos.y = clamp(pos.y, area.minY, area.maxY)
}

const playAction = (key, fade = 0.24) => {
  const next = actions[key]
  if (!next || next === currentAction) return
  next.reset()
  next.setEffectiveWeight(1)
  next.setEffectiveTimeScale(1)
  next.fadeIn(fade).play()
  if (currentAction) currentAction.fadeOut(fade)
  currentAction = next
}

/** 智能任务工作台是否正在干活：分析中 / 提交任务 / 执行中 / 结果核对中 */
const aiStore = useAiStore()
const aiWorking = computed(() => {
  const phase = aiStore.task?.operation?.phase
  return aiStore.thinking || aiStore.taskLoading || phase === 'RUNNING' || phase === 'RECONCILING'
})

/** 常态：站着呼吸，只在打招呼 / 思考 / 打瞌睡时才换动作 */
const enterStand = (fade = 0.3) => {
  if (aiWorking.value) {
    enterThinking()
    return
  }
  mode = 'stand'
  showMarks.value = false
  showBubble.value = false
  eyeTarget = 0
  playAction('stand', fade)
  scheduleChat()
}

/** 首次进入页面：连播两次招手，播完自动回到站立 */
const playGreeting = () => {
  const greeting = actions.greeting
  if (!greeting) {
    enterStand(0)
    return
  }
  mode = 'greet'
  clearChatTimers()
  showMarks.value = false
  eyeTarget = 0
  bubbleText.value = pickGreeting()
  showBubble.value = true
  updateBubbleStyle()
  currentAction?.fadeOut(0.2)
  greeting.reset()
  greeting.setLoop(THREE.LoopRepeat, GREET_LOOPS)
  greeting.clampWhenFinished = true
  greeting.setEffectiveWeight(1)
  greeting.fadeIn(0).play()
  currentAction = greeting
}

const enterThinking = () => {
  mode = 'thinking'
  clearChatTimers()
  showMarks.value = true
  marksKind.value = 'question'
  showBubble.value = false
  eyeTarget = 0
  playAction('thinking', 0.4)
}

const enterDoze = () => {
  mode = 'doze'
  clearChatTimers()
  marksKind.value = 'zzz'
  showMarks.value = true
  showBubble.value = false
  eyeTarget = 1
  playAction('doze', 0.6)
}

/** 用户有操作就唤醒 */
const wakeUp = () => {
  lastActivity = performance.now()
  // 用户刚操作完，把下一次搭话的计时重新开始，避免用户正忙时被搭话打断
  if (mode === 'stand') scheduleChat()
  if (mode !== 'doze') return
  eyeTarget = 0
  enterStand()
}

/** 清理搭话相关定时器 */
const clearChatTimers = () => {
  clearTimeout(chatTimer)
  clearTimeout(chatHideTimer)
  chatTimer = null
  chatHideTimer = null
}

/** 安排下一次搭话（从现在起 30~60 秒后） */
const scheduleChat = () => {
  if (disposed) return
  clearTimeout(chatTimer)
  const delay = (CHAT_GAP_MIN + Math.random() * (CHAT_GAP_MAX - CHAT_GAP_MIN)) * 1000
  chatTimer = setTimeout(sayChat, delay)
}

/** 桌宠主动说一句话，仅在清醒站立时显示 */
const sayChat = () => {
  chatTimer = null
  if (mode !== 'stand' || aiWorking.value || disposed) {
    scheduleChat()
    return
  }
  bubbleText.value = pickChat()
  showBubble.value = true
  nextTick(updateBubbleStyle)
  clearTimeout(chatHideTimer)
  chatHideTimer = setTimeout(() => {
    showBubble.value = false
    chatHideTimer = null
    scheduleChat()
  }, CHAT_SHOW * 1000)
}

/** 把额外的低头角度烘进 Doze 动作关键帧：每帧改骨骼会污染混合器基准，唤醒后头会一直转 */
const amplifyDozePitch = (clip) => {
  const euler = new THREE.Euler()
  const extra = new THREE.Quaternion()
  const quat = new THREE.Quaternion()
  for (const track of clip.tracks) {
    const [bone, property] = track.name.split('.')
    const pitch = DOZE_EXTRA_PITCH[bone]
    if (property !== 'quaternion' || pitch === undefined) continue
    euler.set((pitch * Math.PI) / 180, 0, 0)
    extra.setFromEuler(euler)
    for (let i = 0; i < track.values.length; i += 4) {
      quat.fromArray(track.values, i)
      quat.multiply(extra)
      quat.toArray(track.values, i)
    }
  }
  return clip
}

/** 气泡底部对齐到桌宠头顶上方，水平优先居中于桌宠；若会溢出视口则收敛到内侧，避免被 pet-layer 的 overflow 裁掉 */
const updateBubbleStyle = () => {
  const el = bubbleEl.value
  const half = (el?.offsetWidth || 0) / 2
  const margin = 8
  const cx = half > 0 ? clamp(pos.x, half + margin, viewport.width - half - margin) : pos.x
  const targetY = viewport.height - pos.y - PET_HEIGHT - 14
  bubbleStyle.value = {
    '--bx': `${cx}px`,
    '--by': `${targetY}px`,
  }
}

const applyTransform = () => {
  const scale = PET_HEIGHT
  petRoot.position.set(pos.x - viewport.width / 2, pos.y - viewport.height / 2, 0)
  petRoot.scale.setScalar(scale)
  petRoot.rotation.y = FACE_CAMERA

  updateBubbleStyle()

  const el = hitEl.value
  if (!el) return
  marksStyle.value = {
    transform: `translate3d(${pos.x + PET_HEIGHT * 0.1}px, ${viewport.height - pos.y - PET_HEIGHT - 6}px, 0)`,
  }
  const width = scale * 0.62
  const height = scale
  el.style.width = `${width}px`
  el.style.height = `${height}px`
  el.style.transform = `translate3d(${pos.x - width / 2}px, ${viewport.height - pos.y - height}px, 0)`
}

const createShadowTexture = () => {
  const size = 128
  const canvas = document.createElement('canvas')
  canvas.width = size
  canvas.height = size
  const context = canvas.getContext('2d')
  const gradient = context.createRadialGradient(size / 2, size / 2, 0, size / 2, size / 2, size / 2)
  gradient.addColorStop(0, 'rgba(23, 42, 66, 0.34)')
  gradient.addColorStop(0.55, 'rgba(23, 42, 66, 0.16)')
  gradient.addColorStop(1, 'rgba(23, 42, 66, 0)')
  context.fillStyle = gradient
  context.fillRect(0, 0, size, size)
  const texture = new THREE.CanvasTexture(canvas)
  texture.colorSpace = THREE.SRGBColorSpace
  return texture
}

/** 模型高度归一到 1、脚底落在 y=0，便于直接用像素高度控制大小 */
const normalizeModel = (model) => {
  const bounds = new THREE.Box3().setFromObject(model)
  const size = new THREE.Vector3()
  bounds.getSize(size)
  const center = new THREE.Vector3()
  bounds.getCenter(center)
  model.position.set(-center.x, -bounds.min.y, -center.z)
  const holder = new THREE.Group()
  holder.scale.setScalar(1 / (size.y || 1))
  holder.add(model)
  return holder
}

/** 思考动画整条链都会左右扭转（头部最大 30°，髋部 17°），面屏上的眼睛转到一定角度就会被遮住，这里把偏航压到很小 */
const YAW_DAMP = { hips: 0.1, spine: 0.15, chest: 0.15, upperChest: 0.15, neck: 0, head: 0 }
/** 抬起来的手会挡在脸前，把左臂动作收一半，保留思考感又不遮眼 */
const POSE_DAMP = { leftUpperArm: 0.4, leftLowerArm: 0.4, leftHand: 0.4 }

const keepFacingForward = (clip, dampArms = true) => {
  const euler = new THREE.Euler()
  const quat = new THREE.Quaternion()
  const rest = new THREE.Quaternion()
  for (const track of clip.tracks) {
    const [bone, property] = track.name.split('.')
    if (property !== 'quaternion') continue
    const yawFactor = YAW_DAMP[bone]
    const poseFactor = dampArms ? POSE_DAMP[bone] : undefined
    if (yawFactor === undefined && poseFactor === undefined) continue
    for (let i = 0; i < track.values.length; i += 4) {
      quat.fromArray(track.values, i)
      if (poseFactor !== undefined) quat.slerp(rest, 1 - poseFactor)
      if (yawFactor !== undefined) {
        euler.setFromQuaternion(quat, 'YXZ')
        euler.y *= yawFactor
        quat.setFromEuler(euler)
      }
      quat.toArray(track.values, i)
    }
  }
  return clip
}

/** 站立呼吸：在招手最后一帧的姿势上，让胸/上胸/头轻轻转 1.1°/0.7°/1.4° */
const BREATH_PITCH = { chest: 1.1, upperChest: 0.7, head: 1.4 }
const BREATH_PERIOD = 2.67
const BREATH_SAMPLES = 24

/** 把「招手最后一帧 + 呼吸摆动」烘成一段循环动作，运行时交给混合器，避免每帧改骨骼污染基准 */
const buildIdleClip = (source) => {
  const count = BREATH_SAMPLES + 1
  const times = new Float32Array(count)
  for (let i = 0; i < count; i++) times[i] = (i / BREATH_SAMPLES) * BREATH_PERIOD
  const euler = new THREE.Euler()
  const waveQuat = new THREE.Quaternion()
  const boneQuat = new THREE.Quaternion()
  const tracks = []
  for (const track of source.tracks) {
    const size = track.values.length / track.times.length
    const base = Array.from(track.values.subarray(track.values.length - size))
    const values = new Float32Array(count * size)
    const [bone, property] = track.name.split('.')
    const pitch = property === 'quaternion' ? BREATH_PITCH[bone] : undefined
    for (let i = 0; i < count; i++) {
      if (pitch === undefined) {
        values.set(base, i * size)
        continue
      }
      euler.set(((pitch * Math.sin((times[i] / BREATH_PERIOD) * Math.PI * 2)) * Math.PI) / 180, 0, 0)
      waveQuat.setFromEuler(euler)
      boneQuat.fromArray(base).multiply(waveQuat)
      boneQuat.toArray(values, i * size)
    }
    const Track = property === 'quaternion' ? THREE.QuaternionKeyframeTrack : THREE.VectorKeyframeTrack
    tracks.push(new Track(track.name, times, values))
  }
  return new THREE.AnimationClip('Idle', BREATH_PERIOD, tracks)
}

const setupActions = (animations) => {
  const clips = {}
  for (const clip of animations) clips[clip.name] = clip
  const map = { greeting: 'Greeting', thinking: 'Thinking', doze: 'Doze' }
  for (const [key, name] of Object.entries(map)) {
    if (!clips[name]) continue
    // 打招呼要保留挥手动作，只压偏航；思考动作额外收敛抬手，避免遮住眼睛
    if (key === 'greeting' || key === 'thinking') keepFacingForward(clips[name], key === 'thinking')
    if (key === 'doze') amplifyDozePitch(clips[name])
    const action = mixer.clipAction(clips[name])
    action.setLoop(THREE.LoopRepeat, Infinity)
    actions[key] = action
  }
  // 站立 = 招手定格姿势 + 轻微呼吸
  if (clips.Greeting) {
    const idle = mixer.clipAction(buildIdleClip(clips.Greeting))
    idle.setLoop(THREE.LoopRepeat, Infinity)
    actions.stand = idle
  }
}

const onModelLoaded = (gltf) => {
  if (disposed) return
  const model = gltf.scene

  // 眼睛贴片法线朝向是反的、又嵌在面屏里，直接关闭背面剔除+深度比较，让它稳定显示在脸部
  model.traverse((object) => {
    if (!object.isMesh || object.material?.name !== 'M_Eye') return
    const material = object.material
    material.side = THREE.DoubleSide
    material.depthTest = false
    material.depthWrite = false
    material.needsUpdate = true
    object.renderOrder = 1
    // 记录原始发光参数，打瞌睡时用来「闭眼」
    if (!eyeMaterial) {
      eyeMaterial = material
      eyeBaseColor = material.color.clone()
      eyeBaseIntensity = material.emissiveIntensity ?? 1
    }
  })

  petRoot = new THREE.Group()
  petRoot.add(normalizeModel(model))

  const shadow = new THREE.Mesh(
    new THREE.PlaneGeometry(0.78, 0.26),
    new THREE.MeshBasicMaterial({
      map: createShadowTexture(),
      transparent: true,
      depthWrite: false,
    }),
  )
  shadow.position.set(0, 0.004, 0.12)
  petRoot.add(shadow)

  scene.add(petRoot)

  mixer = new THREE.AnimationMixer(model)
  mixer.addEventListener('finished', onActionFinished)
  setupActions(gltf.animations)

  loaded = true
  clampPos()
  applyTransform()
  if (aiWorking.value) enterThinking()
  else playGreeting()
  if (hitEl.value) hitEl.value.style.display = 'block'
  if (stageEl.value) stageEl.value.classList.add('is-ready')
}

/** 招手播满两次后回到站立 */
const onActionFinished = (event) => {
  if (event.action !== actions.greeting) return
  if (mode !== 'greet') return
  showBubble.value = false
  enterStand(0.35)
}

const startLoad = () => {
  const draco = new DRACOLoader()
  draco.setDecoderPath(DRACO_URL)
  loader = new GLTFLoader()
  loader.setDRACOLoader(draco)
  loader.load(
    PET_URL,
    onModelLoaded,
    undefined,
    (error) => {
      console.warn('[DesktopPet] 桌宠模型加载失败', error)
    },
  )
}

const resize = () => {
  const stage = stageEl.value
  if (!stage || !renderer) return
  viewport.width = stage.clientWidth || window.innerWidth
  viewport.height = stage.clientHeight || window.innerHeight
  renderer.setSize(viewport.width, viewport.height, false)
  camera.left = -viewport.width / 2
  camera.right = viewport.width / 2
  camera.top = viewport.height / 2
  camera.bottom = -viewport.height / 2
  camera.updateProjectionMatrix()
  if (loaded) {
    clampPos()
    applyTransform()
  }
}

const tick = (now) => {
  rafId = requestAnimationFrame(tick)
  const delta = Math.min((now - lastFrame) / 1000, 0.05)
  lastFrame = now
  if (!loaded) {
    renderer.render(scene, camera)
    return
  }
  mixer.update(delta)
  if (eyeMaterial) {
    eyeClose += (eyeTarget - eyeClose) * Math.min(1, delta * EYE_FADE_SPEED)
    eyeMaterial.emissiveIntensity = eyeBaseIntensity * (1 - eyeClose)
    eyeMaterial.color.copy(eyeBaseColor).lerp(EYE_DARK, eyeClose)
  }
  if (mode === 'stand' && !aiWorking.value && now - lastActivity > idleThreshold * 1000) {
    idleThreshold = IDLE_MIN + Math.random() * (IDLE_MAX - IDLE_MIN)
    enterDoze()
  }
  renderer.render(scene, camera)
}

const onPointerDown = (event) => {
  if (event.button !== 0 || !loaded) return
  showBubble.value = false
  clearChatTimers()
  dragging = true
  dragMoved = false
  dragStart.x = event.clientX
  dragStart.y = event.clientY
  dragOffset.x = pos.x - event.clientX
  dragOffset.y = pos.y - (viewport.height - event.clientY)
  mode = 'drag'
  playAction('stand', 0.12)
  event.currentTarget.setPointerCapture?.(event.pointerId)
  event.currentTarget.classList.add('is-grabbing')
}

const onPointerMove = (event) => {
  if (!dragging) return
  if (Math.hypot(event.clientX - dragStart.x, event.clientY - dragStart.y) > 4) dragMoved = true
  pos.x = event.clientX + dragOffset.x
  pos.y = viewport.height - event.clientY + dragOffset.y
  clampPos()
  applyTransform()
}

const onPointerUp = (event) => {
  if (!dragging) return
  dragging = false
  event.currentTarget.releasePointerCapture?.(event.pointerId)
  event.currentTarget.classList.remove('is-grabbing')
  if (dragMoved) {
    enterStand()
    return
  }
  aiStore.openTask()
  // 点击打开工作台后回到站立；若 AI 随即开始干活，会自动切到思考态
  if (mode === 'drag') enterStand()
}

const onVisibilityChange = () => {
  lastFrame = performance.now()
  wakeUp()
}

/** 任意鼠标/键盘/触摸操作都算「用户在操作」 */
const ACTIVITY_EVENTS = ['mousemove', 'mousedown', 'wheel', 'keydown', 'touchstart', 'scroll']

/** 工作台一开始干活就进入思考，干完回到站立 */
watch(aiWorking, (busy) => {
  if (!loaded) return
  if (busy) enterThinking()
  else enterStand()
})

/** 气泡显示后 DOM 才有真实宽度，nextTick 再收敛一次位置，避免首帧溢出被裁 */
watch(showBubble, (visible) => {
  if (!visible) return
  nextTick(updateBubbleStyle)
})

onMounted(() => {  const stage = stageEl.value
  if (!stage) return

  const canvas = document.createElement('canvas')
  let contextError = ''
  canvas.addEventListener('webglcontextcreationerror', (event) => {
    contextError = event.statusMessage || '未知原因'
  })
  try {
    renderer = new THREE.WebGLRenderer({ canvas, antialias: true, alpha: true })
  } catch {
    renderer = null
  }
  if (!renderer || !renderer.getContext()) {
    // 浏览器禁用了 WebGL（关闭硬件加速、内置预览器等），桌宠无法绘制，给出明确提示而不是静默空白
    console.warn(
      `[DesktopPet] 无法创建 WebGL 上下文，桌宠不会显示。原因：${contextError || '浏览器不支持 WebGL2'}`,
    )
    renderer = null
    return
  }
  renderer.setPixelRatio(Math.min(window.devicePixelRatio || 1, 2))
  renderer.setClearAlpha(0)
  // 动态创建的 canvas 拿不到 scoped 样式，必须内联设置尺寸，否则高分屏（DPR 2）下会被撑成两倍大而画到可视区域外
  canvas.style.display = 'block'
  canvas.style.width = '100%'
  canvas.style.height = '100%'
  stage.appendChild(canvas)

  scene = new THREE.Scene()
  // 正交相机拉远一些，near 面不能切到模型：模型深度约 ±20，相机在 z=50、near=1 时可视范围是 z<49
  camera = new THREE.OrthographicCamera(-1, 1, 1, -1, 1, 200)
  camera.position.z = 50
  lastFrame = performance.now()

  const hemisphere = new THREE.HemisphereLight(0xffffff, 0xb9c7d8, 1.55)
  scene.add(hemisphere)
  const key = new THREE.DirectionalLight(0xffffff, 1.5)
  key.position.set(1.4, 2.4, 3)
  scene.add(key)
  const rim = new THREE.DirectionalLight(0xcfe2f5, 0.9)
  rim.position.set(-2, 1.2, 1.5)
  scene.add(rim)

  viewport.width = stage.clientWidth || window.innerWidth
  viewport.height = stage.clientHeight || window.innerHeight
  const area = roamArea()
  pos.x = area.maxX - 40
  pos.y = area.minY

  resize()
  resizeObserver = new ResizeObserver(resize)
  resizeObserver.observe(stage)
  // 不同欢迎语长度不同，气泡宽度变化时重新收敛水平位置，保证完整可见
  bubbleResizeObserver = new ResizeObserver(() => {
    if (showBubble.value) updateBubbleStyle()
  })
  if (bubbleEl.value) bubbleResizeObserver.observe(bubbleEl.value)
  document.addEventListener('visibilitychange', onVisibilityChange)
  lastActivity = performance.now()
  for (const name of ACTIVITY_EVENTS) {
    window.addEventListener(name, wakeUp, { passive: true })
  }

  startLoad()
  rafId = requestAnimationFrame(tick)
})

onBeforeUnmount(() => {
  disposed = true
  clearChatTimers()
  cancelAnimationFrame(rafId)
  resizeObserver?.disconnect()
  bubbleResizeObserver?.disconnect()
  document.removeEventListener('visibilitychange', onVisibilityChange)
  for (const name of ACTIVITY_EVENTS) {
    window.removeEventListener(name, wakeUp)
  }
  mixer?.stopAllAction()
  scene?.traverse((object) => {
    object.geometry?.dispose()
    const materials = Array.isArray(object.material) ? object.material : [object.material]
    for (const material of materials) {
      material?.map?.dispose()
      material?.dispose()
    }
  })
  renderer?.dispose()
  renderer?.domElement.remove()
  renderer = null
  scene = null
  mixer = null
  petRoot = null
  loaded = false
})
</script>

<template>
  <div ref="stageEl" class="pet-layer" aria-hidden="true">
    <div
      ref="hitEl"
      class="pet-hit"
      title="点我打开智能任务工作台"
      @pointerdown="onPointerDown"
      @pointermove="onPointerMove"
      @pointerup="onPointerUp"
      @pointercancel="onPointerUp"
    ></div>
    <div v-show="showMarks" class="pet-marks" :class="{ 'is-zzz': marksKind === 'zzz' }" :style="marksStyle">
      <span>{{ markGlyph }}</span>
      <span>{{ markGlyph }}</span>
      <span>{{ markGlyph }}</span>
    </div>
    <div ref="bubbleEl" class="pet-bubble" :class="{ 'is-show': showBubble }" :style="bubbleStyle">{{ bubbleText }}</div>
  </div>
</template>

<style scoped>
.pet-layer {
  position: fixed;
  inset: 0;
  /* 高于侧栏/抽屉/悬浮预览等普通层，低于弹窗(60)、下拉浮层(80)与 toast(90)，避免遮挡模态交互 */
  z-index: 50;
  overflow: hidden;
  opacity: 0;
  pointer-events: none;
  transition: opacity 0.5s ease;
  contain: layout paint;
  /* 独立成转场组：月视图翻页时不被截进 root 快照，避免转场交叉淡入导致桌宠闪烁 */
  view-transition-name: desktop-pet;
}

.pet-layer.is-ready {
  opacity: 1;
}

.pet-hit {
  position: absolute;
  top: 0;
  left: 0;
  display: none;
  cursor: grab;
  pointer-events: auto;
  touch-action: none;
  user-select: none;
}

.pet-hit.is-grabbing {
  cursor: grabbing;
}

.pet-marks {
  position: absolute;
  top: 0;
  left: 0;
  width: 56px;
  height: 48px;
  pointer-events: none;
  will-change: transform;
}

.pet-marks span {
  position: absolute;
  bottom: 0;
  font-family: "Trebuchet MS", "Segoe UI", system-ui, sans-serif;
  font-weight: 700;
  line-height: 1;
  color: #8bfbe6;
  text-shadow: 0 0 6px rgba(65, 240, 214, 0.9), 0 0 16px rgba(65, 240, 214, 0.5);
  opacity: 0;
  animation: petMarkFloat 2.4s ease-out infinite;
}

.pet-marks span:nth-child(1) {
  left: 0;
  font-size: 14px;
  animation-delay: 0s;
}

.pet-marks span:nth-child(2) {
  left: 19px;
  font-size: 20px;
  animation-delay: 0.8s;
}

.pet-marks span:nth-child(3) {
  left: 42px;
  font-size: 12px;
  animation-delay: 1.6s;
}

@keyframes petMarkFloat {
  0% {
    opacity: 0;
    transform: translate(0, 10px) scale(0.35) rotate(-12deg);
  }
  20% {
    opacity: 1;
    transform: translate(0, 2px) scale(1.08) rotate(5deg);
  }
  40% {
    opacity: 1;
    transform: translate(1px, -6px) scale(1) rotate(-3deg);
  }
  75% {
    opacity: 0.75;
    transform: translate(3px, -18px) scale(0.96) rotate(6deg);
  }
  100% {
    opacity: 0;
    transform: translate(5px, -30px) scale(0.9) rotate(10deg);
  }
}

/* 打瞌睡：Z 字更大、飘得更慢更远 */
.pet-marks.is-zzz span {
  font-weight: 800;
  animation-name: petZFloat;
  animation-duration: 3s;
}

.pet-marks.is-zzz span:nth-child(1) {
  left: 0;
  font-size: 17px;
  animation-delay: 0s;
}

.pet-marks.is-zzz span:nth-child(2) {
  left: 21px;
  font-size: 23px;
  animation-delay: 1s;
}

.pet-marks.is-zzz span:nth-child(3) {
  left: 46px;
  font-size: 14px;
  animation-delay: 2s;
}

@keyframes petZFloat {
  0% {
    opacity: 0;
    transform: translate(0, 12px) scale(0.5) rotate(-8deg);
  }
  15% {
    opacity: 1;
    transform: translate(0, 6px) scale(1) rotate(4deg);
  }
  45% {
    opacity: 1;
    transform: translate(6px, -6px) scale(1.05) rotate(-2deg);
  }
  75% {
    opacity: 0.8;
    transform: translate(12px, -20px) scale(1) rotate(5deg);
  }
  100% {
    opacity: 0;
    transform: translate(18px, -34px) scale(0.85) rotate(8deg);
  }
}

/* 招手时的欢迎气泡：底部中心对齐桌宠头顶，水平居中 */
.pet-bubble {
  position: absolute;
  top: 0;
  left: 0;
  max-width: 200px;
  padding: 8px 14px;
  font-family: var(--font-family-base);
  font-size: 13px;
  font-weight: 500;
  line-height: 1.4;
  color: var(--color-text-primary);
  background: var(--color-bg-card);
  border: 1px solid var(--color-border);
  border-radius: 12px;
  box-shadow: var(--shadow-hover);
  white-space: nowrap;
  pointer-events: none;
  transform: translate3d(var(--bx, 0px), var(--by, 0px), 0) translate(-50%, -100%) scale(0.7);
  transform-origin: bottom center;
  opacity: 0;
  transition: opacity 0.28s ease, transform 0.34s cubic-bezier(0.34, 1.56, 0.64, 1);
  will-change: transform, opacity;
}

.pet-bubble.is-show {
  opacity: 1;
  transform: translate3d(var(--bx, 0px), var(--by, 0px), 0) translate(-50%, -100%) scale(1);
}

.pet-bubble::after {
  content: '';
  position: absolute;
  left: 50%;
  bottom: -6px;
  width: 11px;
  height: 11px;
  background: var(--color-bg-card);
  border-right: 1px solid var(--color-border);
  border-bottom: 1px solid var(--color-border);
  border-radius: 2px;
  transform: translateX(-50%) rotate(45deg);
}
</style>

<style>
/* 桌宠独立转场组不播放任何动画，月历翻页转场期间保持静态显示，消除新旧快照交叉淡入导致的闪烁 */
::view-transition-group(desktop-pet),
::view-transition-old(desktop-pet),
::view-transition-new(desktop-pet) {
  animation: none;
}
</style>
