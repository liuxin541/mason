/**
 * V3-2 正式 3D 渲染层：three 场景 + 数据驱动更新（墙体/人员/火焰粒子/体积烟雾/火光）+ 环境楼体。
 *
 * 从旧页（web/legacy/fireescape.v1.html）逐段移植：
 *   5. init3D / loadBuildingModel / applyEnvironment / loadGLTF / EnvRenderers（bim-glb / procedural / grid2d / blender-glb）
 *   6. update3DWorld / buildPersonMeshes / resizeCanvas / frameScene / animate / 飞行模式 / 剖面模式
 * 约定：三维对象与大数组只存在本模块的普通字段里，绝不进 Vue 响应式；页面只通过 setState / applySmokeVolume 每步推数据。
 * 平面图（minimap）、楼层条、房间监控、漫游以外的 UI 工具仍归 V3-3。
 */
import { AdditiveBlending as T_AdditiveBlending, AmbientLight as T_AmbientLight, Box3 as T_Box3, BoxGeometry as T_BoxGeometry, BufferGeometry as T_BufferGeometry, Clock as T_Clock, Color as T_Color, DirectionalLight as T_DirectionalLight, DoubleSide as T_DoubleSide, DynamicDrawUsage as T_DynamicDrawUsage, Float32BufferAttribute as T_Float32BufferAttribute, Group as T_Group, InstancedMesh as T_InstancedMesh, Material as T_Material, Matrix4 as T_Matrix4, Mesh as T_Mesh, MeshBasicMaterial as T_MeshBasicMaterial, MeshLambertMaterial as T_MeshLambertMaterial, MeshStandardMaterial as T_MeshStandardMaterial, NormalBlending as T_NormalBlending, Object3D as T_Object3D, PerspectiveCamera as T_PerspectiveCamera, PlaneGeometry as T_PlaneGeometry, PointLight as T_PointLight, Scene as T_Scene, SphereGeometry as T_SphereGeometry, Sprite as T_Sprite, SpriteMaterial as T_SpriteMaterial, Vector3 as T_Vector3, WebGLRenderer as T_WebGLRenderer } from 'three'
import { OrbitControls } from 'three/addons/controls/OrbitControls.js'
import { GLTFLoader } from 'three/addons/loaders/GLTFLoader.js'
import { PointerLockControls } from 'three/addons/controls/PointerLockControls.js'
import { getApiBase, getJson } from '@/api/http'
import { addLog } from '@/stores/ui'
import { FireParticleSystem, disposeGlowTexture, makeGlowTexture } from './fire'
import { VolumeSmoke } from './smokeVolume'
import { mark, tryMarkTTI, reportFrameWindow, reportRender } from '@/stores/perf'
import { T_AMB, type EnvContract, type EnvSolid, type FireSource, type RenderState, type SmokeVolumeData } from './types'

export type ModelMode = 'simple' | 'building'

/** V3-16：常用观察视角（iso=默认 3/4 全景；后续三档只改方向不改中心） */
export type ViewPreset = 'iso' | 'top' | 'front' | 'side'

const ENV_RENDERER_KEY = 'mason.envRenderer'

export interface StageInfo {
  modelMode: ModelMode
  building: boolean
  /** 当前楼体来源：bim-glb / blender-glb / procedural / grid2d；无楼体为 null */
  buildingSource: string | null
  voxel: boolean
  voxelCount: number
  persons: number
  fireSources: number
  fireLights: number
  smokeMesh: boolean
  smokeDims: { w: number; h: number; d: number }
  cameraFramed: boolean
  canvasW: number
  canvasH: number
}

/** 平面图相机标记 / 点击定位所需的相机快照（V3-3b） */
export interface StageCamInfo {
  x: number
  z: number
  yaw: number
  walkMode: boolean
  dx: number
}

export interface RenderStage {
  setState(d: RenderState): void
  /** 相机快照（平面图相机标记） */
  getCamInfo(): StageCamInfo
  /** 点击平面图定位主视图（旧页 focusMainView） */
  focusVoxel(vx: number, vy: number, floorZ: number): void
  /** 地图弹窗打开时禁用轨道控制（旧页 controls.enabled = false / true） */
  setControlsEnabled(enabled: boolean): void
  applySmokeVolume(data: SmokeVolumeData): void
  setModelMode(mode: ModelMode): void
  frameScene(d?: RenderState | null): void
  /** V3-16：快速切换观察视角（iso 全景 / top 俯视 / front 正面 / side 侧面） */
  setViewPreset(preset: ViewPreset): void
  resetScene(): void
  onEngineSwitch(): void
  /** V3-8：场景切换后重新拉 /environment，并按新网格与模型地址重绘楼体 */
  refreshEnvironment(): void
  /** V3-9：教学楼楼层聚焦（null=整栋；2~4=只显示该层内构并隐藏外壳，配合逐层仿真） */
  setFloorFocus(floor: number | null): void
  /** 切换环境渲染器（纯前端视图；存 localStorage 并按当前 ENV 重绘） */
  setEnvRenderer(id: string): void
  getEnvRenderer(): string
  getInfo(): StageInfo
  dispose(): void
}

type EnvRendererId = 'bim-glb' | 'procedural' | 'grid2d' | 'blender-glb' | 'teaching-glb'
type BlenderModelId = 'blender-glb' | 'teaching-glb'

/** V3-6：Blender 导出的外观模型（classpath 资源，由 /models 静态路由提供） */
const BLENDER_MODELS: Record<BlenderModelId, { rel: string; label: string }> = {
  'blender-glb': { rel: '/models/three_story_building.glb', label: 'Blender 三层小楼' },
  'teaching-glb': { rel: '/models/teaching_building.glb', label: 'Blender 教学楼' }
}
type LightWithBase = T_PointLight & { baseIntensity?: number }

function fireSourcesKey(srcs: FireSource[] | undefined): string {
  try {
    return JSON.stringify((srcs || []).map((f) => [f.x, f.y, f.z]))
  } catch {
    return '' + (srcs || []).length
  }
}

class RenderStageImpl implements RenderStage {
  private readonly scene: T_Scene
  private readonly camera: T_PerspectiveCamera
  private readonly renderer: T_WebGLRenderer
  private readonly controls: OrbitControls
  private readonly pointerLockControls: PointerLockControls
  private readonly container: HTMLElement | null

  private voxelMesh: T_InstancedMesh | null = null
  /**
   * V3-4 性能：人员从「每人一个 Mesh」改成单个 InstancedMesh（1 次 draw call，颜色走 instanceColor：
   * 白=未知、蓝=已知出口、绿=已采信广播）。容量按需扩容（>=64 起），不动仿真数据。
   */
  private personMesh: T_InstancedMesh | null = null
  private personMaterial: T_MeshLambertMaterial | null = null
  private personCapacity = 0
  private personGeoRadius = 0
  private personDummy = new T_Object3D()
  private personColor = new T_Color()
  private buildingGroup: T_Group | null = null
  private buildingSource: 'bim-glb' | 'blender-glb' | 'teaching-glb' | 'procedural' | 'grid2d' | null = null
  /** 环境渲染器切换令牌：异步 glb 回来时若已切走则丢弃，避免旧模型盖住新视图 */
  private envLoadToken = 0

  private currentData: RenderState | null = null
  private lastStep = -1
  private lastGridKey: string | null = null
  private lastWallGridKey: string | null = null
  private cameraFramed = false
  private personCount = 0
  /** V3-16：最近一次取景的楼体包围盒 / 基准距离，供视角预设与复位复用 */
  private homeView: { center: T_Vector3; radius: number; dist: number; box: T_Box3 } | null = null
  /** V3-16：视角预设的平滑过渡（用户一操作轨道控制即取消） */
  private viewTween: {
    fromPos: T_Vector3
    fromTarget: T_Vector3
    toPos: T_Vector3
    toTarget: T_Vector3
    start: number
    dur: number
  } | null = null

  // 环境契约（environment-v1）
  private ENV: EnvContract | null = null
  private voxelSize = 0.5
  private originOffset: [number, number, number] = [0, 0, 0]
  private dx = 0.5
  private dz = 0.5
  private envRenderer: EnvRendererId

  // 粒子 / 光
  private readonly clock = new T_Clock()
  private readonly fireParticles: FireParticleSystem
  private readonly volumeSmoke: VolumeSmoke
  private fireLights: LightWithBase[] = []
  private fireGlows: T_Sprite[] = []
  private lastParticleStep = -1
  private lastFireSourceKey = ''
  private fpsFrames = 0
  private fpsWindowStart = 0
  private currentFps = 60
  private lastFrameTs = 0
  private frameDurations: number[] = []
  private firstFrameMarked = false

  // 模型模式 / 漫游 / 剖面
  private modelMode: ModelMode = 'simple'
  private walkMode = false
  private clipMode = false
  /** V3-9：教学楼楼层聚焦（null=整栋；2~4=聚焦该层，外墙/窗/其它层隐藏） */
  private floorFocus: number | null = null
  private readonly moveKeys = { w: false, a: false, s: false, d: false, space: false, shift: false }
  private readonly moveVelocity = new T_Vector3()
  private readonly moveDirection = new T_Vector3()
  private prevTime = performance.now()

  private raf = 0
  private disposed = false
  private readonly ro: ResizeObserver | null = null
  private readonly onKeyDown = (e: KeyboardEvent): void => this.handleKeyDown(e)
  private readonly onKeyUp = (e: KeyboardEvent): void => this.handleKeyUp(e)
  private readonly onWindowResize = (): void => this.resize()

  constructor(private readonly canvas: HTMLCanvasElement) {
    const savedEnv = (localStorage.getItem(ENV_RENDERER_KEY) || 'bim-glb') as EnvRendererId
    this.envRenderer =
      savedEnv === 'procedural' || savedEnv === 'grid2d' || savedEnv === 'bim-glb' || savedEnv === 'blender-glb' || savedEnv === 'teaching-glb'
        ? savedEnv
        : 'bim-glb'

    this.scene = new T_Scene()
    this.scene.background = new T_Color(0xffffff)
    ;(window as unknown as { __scene?: T_Scene }).__scene = this.scene

    const cw = Math.max(1, canvas.clientWidth)
    const ch = Math.max(1, canvas.clientHeight)
    this.camera = new T_PerspectiveCamera(45, cw / ch, 0.1, 1000)
    this.camera.position.set(50, 30, 50)

    this.renderer = new T_WebGLRenderer({ canvas, antialias: true })
    this.renderer.setPixelRatio(Math.min(window.devicePixelRatio || 1, 1.25)) // ★ 性能：像素比上限 1.25
    this.renderer.setSize(cw, ch)
    this.renderer.shadowMap.enabled = false // ★ 性能：关闭阴影
    ;(window as unknown as { __renderer?: T_WebGLRenderer }).__renderer = this.renderer

    this.controls = new OrbitControls(this.camera, this.renderer.domElement)
    this.controls.enableDamping = true
    this.controls.dampingFactor = 0.08
    this.controls.screenSpacePanning = true
    this.controls.rotateSpeed = 0.75
    this.controls.zoomSpeed = 0.9
    this.controls.panSpeed = 0.8
    // V3-16：限制俯仰，避免转到地面以下/正上方翻面；距离上下限在 frameScene 里按楼体半径设置
    this.controls.minPolarAngle = 0.04
    this.controls.maxPolarAngle = Math.PI / 2 - 0.06
    this.controls.target.set(19, 8, 8)
    this.controls.update()
    // 用户开始拖拽/缩放时立即让出控制权，避免预设过渡与手操打架
    this.controls.addEventListener('start', () => {
      this.viewTween = null
    })
    // 双击画布回到默认 3/4 全景（漫游模式除外）
    this.renderer.domElement.addEventListener('dblclick', () => {
      if (!this.walkMode) this.setViewPreset('iso')
    })

    // ★ PointerLockControls（飞行模式），共用同一个 camera
    this.pointerLockControls = new PointerLockControls(this.camera, this.renderer.domElement)
    this.pointerLockControls.addEventListener('lock', () => {
      console.log('[Walk] 漫游模式已激活')
    })
    this.pointerLockControls.addEventListener('unlock', () => {
      console.log('[Walk] 漫游模式已退出')
      if (this.walkMode) this.exitWalkMode()
    })
    this.scene.add(this.pointerLockControls.getObject())
    this.pointerLockControls.getObject().position.set(50, 30, 50)

    this.scene.add(new T_AmbientLight(0xffffff, 0.6))
    const dirLight = new T_DirectionalLight(0xffffff, 0.8)
    dirLight.position.set(20, 50, 20)
    dirLight.castShadow = false
    this.scene.add(dirLight)

    const loadingTip = document.getElementById('loadingTip')
    if (loadingTip) loadingTip.style.display = 'none'

    this.fireParticles = new FireParticleSystem(this.scene, 2000)
    this.volumeSmoke = new VolumeSmoke(this.scene)

    this.container = canvas.closest('.canvas-container') as HTMLElement | null
    if (this.container && typeof ResizeObserver !== 'undefined') {
      this.ro = new ResizeObserver(() => this.resize())
      this.ro.observe(this.container)
    }
    window.addEventListener('resize', this.onWindowResize)
    document.addEventListener('keydown', this.onKeyDown)
    document.addEventListener('keyup', this.onKeyUp)

    this.resize()
    addLog('3D 引擎加载完毕，按住左键可旋转视角', 'info')
    mark('stage-ready')
    this.lastFrameTs = performance.now()
    this.animate()
  }

  // ------------------------------------------------------------ 尺寸与取景
  private resize(): void {
    const c = this.container || (this.canvas.parentElement as HTMLElement | null)
    // V3-16：画布铺满左栏（扣掉 .canvas-container 12px padding），不再固定 1000:700 留黑边
    const maxW = Math.max(100, (c ? c.clientWidth : 1000) - 24)
    const maxH = Math.max(100, (c ? c.clientHeight : 700) - 24)
    this.canvas.style.width = maxW + 'px'
    this.canvas.style.height = maxH + 'px'
    this.renderer.setSize(maxW, maxH)
    this.camera.aspect = maxW / maxH
    this.camera.updateProjectionMatrix()
  }

  /**
   * V3-16：取景包围盒。glb 常自带整块场地/地坪（又薄又大），若把地坪算进去会把楼挤得很小；
   * 这里按"名称排除 + 超薄且覆盖大部分场地"两条规则剔除地面，只框楼体本身。
   */
  private computeSceneBox(data: RenderState | null): { box: T_Box3; useModel: boolean; skipped: number } {
    const box = new T_Box3()
    if (this.buildingGroup) {
      const full = new T_Box3().setFromObject(this.buildingGroup)
      if (!full.isEmpty()) {
        const fullSize = full.getSize(new T_Vector3())
        const fullDiag = Math.hypot(fullSize.x, fullSize.z)
        const union = new T_Box3()
        const tmp = new T_Box3()
        const size = new T_Vector3()
        let skipped = 0
        this.buildingGroup.updateWorldMatrix(true, true)
        this.buildingGroup.traverse((obj) => {
          const mesh = obj as T_Mesh
          if (!mesh.isMesh) return
          const n = (mesh.name || '').toLowerCase()
          if (/(ground|site|terrain|land|outdoor|地坪|地面|场地)/.test(n)) {
            skipped++
            return
          }
          tmp.setFromObject(mesh)
          if (tmp.isEmpty()) return
          tmp.getSize(size)
          const flat = size.y < Math.max(0.25, fullSize.y * 0.02)
          const wide = fullDiag > 0 && Math.hypot(size.x, size.z) > fullDiag * 0.72
          if (flat && wide) {
            skipped++
            return
          }
          union.union(tmp)
        })
        if (!union.isEmpty()) return { box: union, useModel: true, skipped }
        return { box: full, useModel: true, skipped: 0 }
      }
    }
    const gw = data && data.width ? data.width : 1
    const gh = data && data.height ? data.height : 1
    const gd = data && data.depth ? data.depth : 1
    box.set(new T_Vector3(0, 0, 0), new T_Vector3(gw * this.dx, gd * this.dz, gh * this.dx))
    return { box, useModel: false, skipped: 0 }
  }

  /** 按包围盒各轴半长投影到相机横/纵轴反算相机距离，留 6% 边距（兼顾纵横比/不同视角） */
  private computeFraming(box: T_Box3, dir: T_Vector3): { center: T_Vector3; radius: number; dist: number } {
    const center = box.getCenter(new T_Vector3())
    const size = box.getSize(new T_Vector3())
    const radius = Math.max(1, size.length() / 2)
    const d = dir.clone().normalize()
    const hx = size.x / 2
    const hy = size.y / 2
    const hz = size.z / 2
    const right = new T_Vector3().crossVectors(new T_Vector3(0, 1, 0), d)
    if (right.lengthSq() < 1e-6) right.set(1, 0, 0)
    right.normalize()
    const camUp = new T_Vector3().crossVectors(right, d.clone().negate()).normalize()
    const halfW = Math.abs(right.x) * hx + Math.abs(right.y) * hy + Math.abs(right.z) * hz
    const halfH = Math.abs(camUp.x) * hx + Math.abs(camUp.y) * hy + Math.abs(camUp.z) * hz
    const depthHalf = Math.abs(d.x) * hx + Math.abs(d.y) * hy + Math.abs(d.z) * hz
    const fovV = ((this.camera.fov || 45) * Math.PI) / 180
    const fovH = 2 * Math.atan(Math.tan(fovV / 2) * Math.max(0.2, this.camera.aspect))
    const distV = depthHalf + halfH / Math.tan(fovV / 2)
    const distH = depthHalf + halfW / Math.tan(fovH / 2)
    const dist = Math.max(radius * 1.25, Math.max(distV, distH) * 1.06)
    return { center, radius, dist }
  }

  /** 距离上下限随楼体尺度缩放，避免滚轮把镜头推进墙里或缩到看不见 */
  private applyCameraLimits(radius: number): void {
    this.camera.near = Math.max(0.05, radius / 400)
    this.camera.far = Math.max(200, radius * 40)
    this.controls.minDistance = Math.max(1.5, radius * 0.18)
    this.controls.maxDistance = Math.max(80, radius * 6)
    this.camera.updateProjectionMatrix()
  }

  frameScene = (d?: RenderState | null): void => {
    const data = d || this.currentData
    const { box, useModel, skipped } = this.computeSceneBox(data)
    // V3-16：默认 3/4 视角略降俯角（原 43° 太俯、像看屋顶）；现在约 28°，同时看得到立面与内部
    const dir = new T_Vector3(0.62, 0.46, 0.64).normalize()
    const { center, radius, dist } = this.computeFraming(box, dir)
    this.homeView = { center: center.clone(), radius, dist, box: box.clone() }
    this.viewTween = null
    this.controls.target.copy(center)
    this.camera.position.copy(center).addScaledVector(dir, dist)
    this.applyCameraLimits(radius)
    this.controls.update()
    this.cameraFramed = true
    addLog(
      `🖼️ 3D 取景：${useModel ? '按楼体包围盒' : '按仿真网格'}${skipped ? `（已排除 ${skipped} 块地面/场地）` : ''}（半径 ${radius.toFixed(1)} m，距离 ${dist.toFixed(1)} m）`,
      'info'
    )
  }

  /** V3-16：预设视角平滑切换（400ms ease-out）；没有楼体时先取景再切 */
  setViewPreset(preset: ViewPreset): void {
    if (this.walkMode) return
    if (!this.homeView) this.frameScene(this.currentData)
    const home = this.homeView
    if (!home) return
    const dirs: Record<ViewPreset, [number, number, number]> = {
      iso: [0.62, 0.46, 0.64],
      // 俯视带一点点 z 偏移，避免 lookAt 正下方时相机 up 退化
      top: [0, 1, 0.035],
      front: [0, 0.24, 1],
      side: [1, 0.24, 0.08]
    }
    const dir = new T_Vector3(...dirs[preset]).normalize()
    const { dist } = this.computeFraming(home.box, dir)
    const toPos = home.center.clone().addScaledVector(dir, dist)
    const toTarget = home.center.clone()
    this.viewTween = {
      fromPos: this.camera.position.clone(),
      fromTarget: this.controls.target.clone(),
      toPos,
      toTarget,
      start: performance.now(),
      dur: 400
    }
    addLog(`🎥 切换视角：${preset === 'iso' ? '全景' : preset === 'top' ? '俯视' : preset === 'front' ? '正面' : '侧面'}`, 'info')
  }

  /** V3-16：在帧循环里推进视角平滑过渡 */
  private applyViewTween(): void {
    if (!this.viewTween) return
    const tw = this.viewTween
    const t = Math.min(1, (performance.now() - tw.start) / tw.dur)
    const e = 1 - Math.pow(1 - t, 3)
    this.camera.position.lerpVectors(tw.fromPos, tw.toPos, e)
    this.controls.target.lerpVectors(tw.fromTarget, tw.toTarget, e)
    if (t >= 1) this.viewTween = null
    this.controls.update()
  }

  // ------------------------------------------------------------ 模型模式
  setModelMode(mode: ModelMode): void {
    this.modelMode = mode
    const fpMat = this.fireParticles.material
    if (mode === 'simple') {
      // 清 BIM 建筑，回到体素墙
      if (this.buildingGroup) {
        this.scene.remove(this.buildingGroup)
        this.buildingGroup = null
      }
      this.buildingSource = null
      this.envLoadToken++
      this.clearVoxelMesh()
      this.lastWallGridKey = null
      this.cameraFramed = false
      this.lastGridKey = null
      this.renderer.setClearColor(0xffffff, 1)
      this.scene.background = new T_Color(0xffffff)
      // ★ 白底用普通混合, 火焰颜色饱和清晰
      fpMat.blending = T_NormalBlending
      fpMat.needsUpdate = true
    } else {
      if (this.buildingGroup) {
        this.scene.remove(this.buildingGroup)
        this.buildingGroup = null
      }
      this.buildingSource = null
      this.envLoadToken++
      this.clearVoxelMesh()
      this.lastWallGridKey = null
      this.cameraFramed = false
      this.lastGridKey = null
      this.loadBuildingModel()
      this.renderer.setClearColor(0x111122, 1)
      this.scene.background = new T_Color(0x111122)
      // ★ 深色背景用发光叠加混合, 火焰呈现自发光真实感
      fpMat.blending = T_AdditiveBlending
      fpMat.needsUpdate = true
    }
  }

  private clearVoxelMesh(): void {
    if (this.voxelMesh) {
      this.scene.remove(this.voxelMesh)
      this.voxelMesh.geometry.dispose()
      ;(this.voxelMesh.material as T_Material).dispose()
      this.voxelMesh = null
    }
  }

  private clearPersonGroup(): void {
    if (this.personMesh) {
      this.scene.remove(this.personMesh)
      this.personMesh.geometry.dispose()
      this.personMesh = null
    }
    this.personCapacity = 0
    this.personGeoRadius = 0
    this.personCount = 0
  }

  // ------------------------------------------------------------ 环境契约与楼体
  private envReqSeq = 0
  private loadBuildingModel(): void {
    // 环境信息只从 /environment 读取（唯一契约），再按当前选中的渲染器绘制。
    const seq = ++this.envReqSeq
    getJson<EnvContract>('/environment', 8000)
      .then((env) => {
        if (seq !== this.envReqSeq) return
        if (!env || env.schema !== 'environment-v1') throw new Error('契约版本不匹配')
        this.ENV = env
        this.applyEnvironment(env)
        this.renderEnvironment(env)
      })
      .catch((err) => {
        if (seq !== this.envReqSeq) return
        this.ENV = null
        // 降级路径（如极简引擎无 /environment）：只告警不报错，楼体缺失仍可看墙体/人员/烟雾
        addLog(`[WARN] /environment 不可用（${err}），回退默认坐标，楼体可能与仿真网格不对齐`, 'warn')
        this.renderEnvironment(null)
      })
  }

  /** V3-9：设置教学楼楼层聚焦（仅影响 teaching-glb 的可见节点；null 恢复整栋） */
  setFloorFocus(floor: number | null): void {
    this.floorFocus = floor != null && floor > 1 ? floor : null
    if (this.buildingSource === 'teaching-glb' && this.buildingGroup) {
      this.applyTeachingVisibility()
    }
  }

  /** V3-8：切换模型驱动场景后，丢弃旧楼体并按新契约重建（不重置仿真状态） */
  refreshEnvironment(): void {
    this.clearVoxelMesh()
    this.lastWallGridKey = null
    this.lastGridKey = null
    this.cameraFramed = false
    if (this.buildingGroup) {
      this.scene.remove(this.buildingGroup)
      this.envDisposeGroup(this.buildingGroup)
      this.buildingGroup = null
    }
    this.loadBuildingModel()
  }

  private applyEnvironment(env: EnvContract): void {
    const sc = env.world && env.world.scale
    const cs = Number(sc && sc.cellSizeM ? sc.cellSizeM : env.grid && env.grid.cellSizeM)
    if (cs > 0) {
      this.voxelSize = cs
      this.dx = this.voxelSize
      this.dz = this.voxelSize
    }
    const oo = env.world && env.world.originOffset
    if (Array.isArray(oo) && oo.length >= 3) this.originOffset = oo.map(Number) as [number, number, number]
    ;(env.warnings || []).forEach((w) => addLog('[环境] ' + w, 'info'))
    addLog(
      `环境契约: component=${(env.component || {}).id || '?'}, source=${env.source}, ` +
        `cellSizeM=${this.voxelSize}, voxelsPerSimCell=${sc ? Number(sc.voxelsPerSimCell).toFixed(3) : 'n/a'}, ` +
        `solids=${(env.geometry || {}).solidCount || 0}, ` +
        `originOffset=[${this.originOffset.map((v) => v.toFixed(2)).join(', ')}]`,
      'info'
    )
  }

  private envDisposeGroup(group: T_Group | null): void {
    if (!group) return
    group.traverse((o) => {
      const m = o as T_Mesh
      if (m.geometry) m.geometry.dispose()
      if (m.material) {
        ;(Array.isArray(m.material) ? m.material : [m.material]).forEach((mat) => {
          const mm = mat as T_MeshStandardMaterial
          if (mm.map) mm.map.dispose()
          mm.dispose()
        })
      }
    })
  }

  private envClearGroup(): void {
    this.envLoadToken++ // 使在途的旧 glb 加载回调失效
    if (this.buildingGroup) {
      this.scene.remove(this.buildingGroup)
      this.envDisposeGroup(this.buildingGroup)
      this.buildingGroup = null
    }
    this.buildingSource = null
  }

  /** 按当前选中的渲染器重建环境视图 */
  private renderEnvironment(env: EnvContract | null): void {
    this.envClearGroup()
    const id: EnvRendererId = this.envRenderer
    try {
      if (id === 'procedural') this.renderProcedural(env)
      else if (id === 'grid2d') this.renderGrid2d(env)
      else if (id === 'blender-glb' || id === 'teaching-glb') this.renderBlenderGlb(env, id)
      else this.renderBimGlb(env)
    } catch (e) {
      addLog(`[环境] 渲染器 ${id} 失败：${e instanceof Error ? e.message : String(e)}`, 'error')
    }
  }

  /**
   * V3-6：Blender 导出的外观模型（three_story_building.glb / teaching_building.glb）——独立外观壳/精细教学楼。
   * 按 glb 实际包围盒自动等比缩放并居中到仿真足迹（x/z 平面），底面落在 y=0；
   * 加载失败自动回退程序化几何；没有 /models 路由的引擎（如 noai 桩）同样安全回退，不抛 console error。
   */
  private renderBlenderGlb(env: EnvContract | null, id: BlenderModelId): void {
    const token = this.envLoadToken
    const spec = BLENDER_MODELS[id]
    const rel = spec.rel
    const base = getApiBase()
    const glbPath = base && rel.charAt(0) === '/' ? base + rel : rel
    const loader = new GLTFLoader()
    loader.load(
      glbPath,
      (gltf) => {
        if (this.disposed || token !== this.envLoadToken) return
        const group = gltf.scene
        // glb 自身包围盒（Y 向上；x/z 为足迹，min.y 为底面）——不同模型尺寸无需写死常量
        const modelBox = new T_Box3().setFromObject(group)
        const modelSize = modelBox.getSize(new T_Vector3())
        const modelCenter = modelBox.getCenter(new T_Vector3())
        const mw = Math.max(0.01, modelSize.x)
        const md = Math.max(0.01, modelSize.z)
        // 仿真足迹：优先取环境契约 grid（nx × ny @cellSizeM），其次 /state 网格；都没有就按模型原尺寸 1:1
        let simW = mw
        let simD = md
        const g = env && env.grid
        const cs = Number(g && g.cellSizeM) || this.dx
        if (g && g.nx && g.ny) {
          simW = g.nx * cs
          simD = g.ny * cs
        } else if (this.currentData && this.currentData.width && this.currentData.height) {
          simW = this.currentData.width * this.dx
          simD = this.currentData.height * this.dz
        }
        const fit = Math.max(0.05, Math.min(8, Math.min(simW / mw, simD / md)))
        group.scale.setScalar(fit)
        group.position.set(simW / 2 - modelCenter.x * fit, -modelBox.min.y * fit, simD / 2 - modelCenter.z * fit)
        group.traverse((obj) => {
          const mesh = obj as T_Mesh
          if (mesh.isMesh) mesh.renderOrder = 1 // 建筑在体积烟雾之前渲染
        })
        this.buildingGroup = group
        this.buildingSource = id
        this.scene.add(group)
        if (id === 'teaching-glb') this.applyTeachingVisibility()
        addLog(
          `✅ ${spec.label}加载成功（${rel}，模型 ${mw.toFixed(1)}×${md.toFixed(1)} m → 缩放 ${fit.toFixed(2)}×，仿真足迹 ${simW.toFixed(1)}×${simD.toFixed(1)} m）`,
          'info'
        )
        this.cameraFramed = false
        this.frameScene(this.currentData)
      },
      undefined,
      () => {
        if (this.disposed || token !== this.envLoadToken) return
        addLog(`[WARN] ${spec.label}加载失败（/models 不可用或文件缺失），回退程序化几何`, 'warn')
        if (env && env.geometry && env.geometry.solids && env.geometry.solids.length) {
          this.renderProcedural(env)
        }
      }
    )
  }

  /**
   * V3-8/V3-9：教学楼可见性统一收口。
   * 剖切（C）/楼层聚焦都隐藏外壳（Exterior_/Windows_）；聚焦 F2~F4 时只保留该层带 `_Ln` 的构件，
   * 并隐藏仅属于一层的 Exit_Door_/Exit_Sign_。聚焦解除后恢复所有节点可见。
   */
  private applyTeachingVisibility(): void {
    if (!this.buildingGroup || this.buildingSource !== 'teaching-glb') return
    const focus = this.floorFocus
    const hideShell = this.clipMode || focus != null
    this.buildingGroup.traverse((obj) => {
      const n = obj.name || ''
      if (!n) return
      if (/^(Exterior_|Windows_)/.test(n)) {
        obj.visible = !hideShell
        return
      }
      if (focus == null) {
        obj.visible = true
        return
      }
      if (/^Exit_(Door|Sign)_/.test(n)) {
        obj.visible = focus === 1
        return
      }
      const m = n.match(/_L(\d+)(?:_|$)/)
      if (m) obj.visible = Number(m[1]) === focus
    })
  }

  private renderBimGlb(env: EnvContract | null): void {
    // 契约缺失（/environment 不可用/非 environment-v1）：没有 modelUrl 可依，不发起 GLB 探测请求
    if (!env) {
      addLog('[环境] 未取得环境契约，跳过楼体加载（墙体/人员/烟雾仍正常渲染）', 'warn')
      return
    }
    if (env.render && env.render.modelAvailable === false) {
      addLog('[环境] 当前引擎未提供 building.glb，自动回退程序化几何', 'warn')
      this.renderProcedural(env)
      return
    }
    this.loadGLTF(env)
  }

  private loadGLTF(env: EnvContract | null): void {
    // glTF 由 IfcConvert -y 转为 Y-up；origin_offset 来自 IFC 世界坐标 (Z-up)，需做 Y-Z 互换
    const render = (env && env.render) || {}
    if (render.modelAvailable === false) {
      addLog('[环境] 当前引擎未提供 building.glb，回退方块渲染', 'warn')
      return
    }
    const rel = render.modelUrl || './ifc_output/building.glb'
    // GLTFLoader 走 XHR，不受集中式 API_BASE 包装影响 → 显式拼成目标引擎绝对地址
    const base = getApiBase()
    const glbPath = base && rel.charAt(0) === '/' ? base + rel : rel
    const token = this.envLoadToken
    const loader = new GLTFLoader()
    loader.load(
      glbPath,
      (gltf) => {
        if (this.disposed || token !== this.envLoadToken) return
        const group = gltf.scene
        this.buildingGroup = group
        this.buildingSource = 'bim-glb'
        // 将 glTF 模型平移，使其原点与体素网格原点对齐（Y-Z 互换后）
        group.position.set(-this.originOffset[0], -this.originOffset[2], -this.originOffset[1])
        // ★ 建筑外壳半透明: 外部视角也能看到内部烟雾
        group.traverse((obj) => {
          const mesh = obj as T_Mesh
          if (mesh.isMesh && mesh.material) {
            const mats = Array.isArray(mesh.material) ? mesh.material : [mesh.material]
            mats.forEach((mat) => {
              const m = mat as T_MeshStandardMaterial
              m.transparent = true
              m.opacity = 0.3
              m.depthWrite = false
              m.side = T_DoubleSide
            })
            obj.renderOrder = 1 // 建筑在体积烟雾之前渲染
          }
        })
        this.scene.add(group)
        addLog('✅ 真实建筑模型 (glTF) 加载成功！(半透明, 可透视内部烟雾)', 'info')
        // 模型异步到达后按真实包围盒重取一次景
        this.cameraFramed = false
        this.frameScene(this.currentData)
      },
      undefined,
      (error) => {
        // glb 缺失/加载失败是可恢复降级（墙体与烟雾仍在），降为 warn 不污染控制台 error
        addLog('[WARN] 未找到真实建筑模型，回退到方块渲染模式', 'warn')
        console.warn('[env] gltf load failed', error)
      }
    )
  }

  private envSolidTriangles(so: EnvSolid, out: number[]): void {
    const p = so.polygonXY || []
    const n = Math.floor(p.length / 2)
    if (n < 3) return
    const y0 = Number(so.baseZ) || 0
    const y1 = y0 + (Number(so.heightM) || 2.8)
    const tri = (ax: number, ay: number, az: number, bx: number, by: number, bz: number, cx: number, cy: number, cz: number): void => {
      out.push(ax, ay, az, bx, by, bz, cx, cy, cz)
    }
    for (let i = 1; i < n - 1; i++) {
      tri(p[0], y1, p[1], p[2 * i], y1, p[2 * i + 1], p[2 * i + 2], y1, p[2 * i + 3])
      tri(p[0], y0, p[1], p[2 * i + 2], y0, p[2 * i + 3], p[2 * i], y0, p[2 * i + 1])
    }
    for (let i = 0; i < n; i++) {
      const j = (i + 1) % n
      const x0 = p[2 * i]
      const z0 = p[2 * i + 1]
      const x1 = p[2 * j]
      const z1 = p[2 * j + 1]
      tri(x0, y0, z0, x1, y0, z1, x1, y1, z1)
      tri(x0, y0, z0, x1, y1, z1, x0, y1, z0)
    }
  }

  private envSolidMaterial(kind: string): T_MeshStandardMaterial {
    const palette: Record<string, [number, number]> = {
      wall: [0x64748b, 0.38],
      slab: [0x94a3b8, 0.26],
      exit: [0x16a34a, 0.8],
      column: [0x475569, 0.6],
      door: [0x0ea5e9, 0.7],
      window: [0x38bdf8, 0.35]
    }
    const c = palette[kind] || [0xa8a29e, 0.4]
    return new T_MeshStandardMaterial({
      color: c[0],
      transparent: true,
      opacity: c[1],
      side: T_DoubleSide,
      depthWrite: false,
      roughness: 0.85,
      metalness: 0.0
    })
  }

  private renderProcedural(env: EnvContract | null): void {
    const solids = (env && env.geometry && env.geometry.solids) || []
    if (!solids.length) {
      addLog('[环境] 契约未提供 solids，无法渲染程序化楼体', 'error')
      return
    }
    const byKind: Record<string, number[]> = {}
    for (let i = 0; i < solids.length; i++) {
      const kind = solids[i].kind || 'wall'
      const buf = byKind[kind] || (byKind[kind] = [])
      this.envSolidTriangles(solids[i], buf)
    }
    const group = new T_Group()
    let meshCount = 0
    Object.keys(byKind).forEach((kind) => {
      const arr = byKind[kind]
      if (!arr.length) return
      const geo = new T_BufferGeometry()
      geo.setAttribute('position', new T_Float32BufferAttribute(arr, 3))
      geo.computeVertexNormals()
      const mesh = new T_Mesh(geo, this.envSolidMaterial(kind))
      mesh.renderOrder = 1
      group.add(mesh)
      meshCount++
    })
    this.buildingGroup = group
    this.buildingSource = 'procedural'
    this.scene.add(group)
    const truncated = (env && env.geometry && env.geometry.solidsTruncated) ? '（已截断）' : ''
    addLog(`[环境] 程序化楼体：${solids.length} 个 solids${truncated}，${meshCount} 个材质批次`, 'info')
    this.cameraFramed = false
    this.frameScene(this.currentData)
  }

  private renderGrid2d(env: EnvContract | null): void {
    const g = env && env.grid
    if (!g || !g.nx || !g.ny) {
      addLog('[环境] 契约缺少 grid 尺寸，无法绘制俯视网格', 'error')
      return
    }
    const cs = Number(g.cellSizeM) || 0.5
    const group = new T_Group()
    const floor = new T_Mesh(
      new T_PlaneGeometry(g.nx * cs, g.ny * cs),
      new T_MeshBasicMaterial({ color: 0xe2e8f0, side: T_DoubleSide, transparent: true, opacity: 0.9, depthWrite: false })
    )
    floor.rotation.x = -Math.PI / 2
    floor.position.set((g.nx * cs) / 2, -0.06, (g.ny * cs) / 2)
    group.add(floor)
    const obs = (g.obstacles || []).filter((o) => Array.isArray(o) && o.length >= 2)
    if (obs.length) {
      const inst = new T_InstancedMesh(
        new T_BoxGeometry(cs * 0.9, Math.max(0.05, cs * 0.3), cs * 0.9),
        new T_MeshBasicMaterial({ color: 0x334155 }),
        obs.length
      )
      const m = new T_Matrix4()
      obs.forEach((o, i) => {
        m.makeTranslation((o[0] + 0.5) * cs, cs * 0.15, (o[1] + 0.5) * cs)
        inst.setMatrixAt(i, m)
      })
      inst.instanceMatrix.needsUpdate = true
      group.add(inst)
    }
    const ex = (g.exits || []).filter((e) => e && typeof e.x === 'number')
    if (ex.length) {
      const inst = new T_InstancedMesh(
        new T_BoxGeometry(cs * 0.9, Math.max(0.06, cs * 0.36), cs * 0.9),
        new T_MeshBasicMaterial({ color: 0x16a34a }),
        ex.length
      )
      const m = new T_Matrix4()
      ex.forEach((e, i) => {
        m.makeTranslation((e.x + 0.5) * cs, cs * 0.18, (e.y + 0.5) * cs)
        inst.setMatrixAt(i, m)
      })
      inst.instanceMatrix.needsUpdate = true
      group.add(inst)
    }
    this.buildingGroup = group
    this.buildingSource = 'grid2d'
    this.scene.add(group)
    const scale = env && env.world && env.world.scale
    addLog(
      `[环境] 俯视网格 ${g.nx}×${g.ny} @${cs}m，障碍 ${g.obstacleCount || obs.length}` +
        `，出口 ${ex.length}，voxelsPerSimCell=${scale ? Number(scale.voxelsPerSimCell).toFixed(3) : 'n/a'}`,
      'info'
    )
    this.cameraFramed = false
    this.frameScene(this.currentData)
  }

  /** 环境渲染器（旧页 setEnvRenderer）：只换视图不清零仿真；ENV 尚未加载时下次加载生效 */
  setEnvRenderer(id: string): void {
    if (id !== 'bim-glb' && id !== 'procedural' && id !== 'grid2d' && id !== 'blender-glb' && id !== 'teaching-glb') return
    if (id !== 'teaching-glb') this.floorFocus = null
    this.envRenderer = id
    try {
      localStorage.setItem(ENV_RENDERER_KEY, id)
    } catch {
      /* 隐私模式忽略 */
    }
    this.renderEnvironment(this.ENV)
  }

  getEnvRenderer(): string {
    return this.envRenderer
  }

  // ------------------------------------------------------------ 状态驱动更新
  setState(d: RenderState): void {
    if (!d || this.disposed) return
    this.currentData = d
    // 阶段 1：尺度只由 /environment 契约决定；契约未加载前用 /state.voxelSize 兜底
    if (!this.ENV && d.voxelSize && d.voxelSize > 0) {
      this.voxelSize = d.voxelSize
      this.dx = this.voxelSize
      this.dz = this.voxelSize
    }
    this.update3DWorld(d)

    // ★ GPU 粒子系统：同步火源物理参数与浓度场
    //   性能：仅当仿真步进或火源布局变化时才全网格扫描重建次级火源
    const fsKey = fireSourcesKey(d.fireSources)
    if (d.step !== this.lastParticleStep || fsKey !== this.lastFireSourceKey) {
      this.lastParticleStep = d.step == null ? -1 : d.step
      this.lastFireSourceKey = fsKey
      this.fireParticles.updateSources(d.fireSources, this.dx, this.dz, d.fire || null, d.stride || 1)
    } else {
      // 数据未变：仅刷新主火源位置/强度，跳过全网格高温体素扫描
      this.fireParticles.updateSources(d.fireSources, this.dx, this.dz, null, d.stride || 1)
    }
    this.updateFireLights(d)

    // ★ 首次或网格尺寸变化时自动框住整个建筑（切换地图后自动重置相机）
    const gridKey = d.width + 'x' + d.height + 'x' + d.depth + '|' + (this.buildingGroup ? 'bim' : 'grid')
    if (this.lastGridKey !== gridKey) {
      this.lastGridKey = gridKey
      this.cameraFramed = false
    }
    if (!this.cameraFramed && d.width && d.depth) {
      this.cameraFramed = true
      this.frameScene(d)
    }
    if (this.lastStep !== d.step) this.lastStep = d.step == null ? -1 : d.step
  }

  private update3DWorld(data: RenderState): void {
    const depth = data.depth || 8
    const st = data.stride || 1
    const obstacle = data.obstacle
    const w = obstacle && obstacle[0] ? obstacle[0].length : Math.ceil((data.width || 0) / st)
    const h = obstacle && obstacle[0] && obstacle[0][0] ? obstacle[0][0].length : Math.ceil((data.height || 0) / st)

    // V3-4：人员改用单个 InstancedMesh 原地更新（不再每步删建 Mesh / Group）
    this.buildPersonInstances(data)

    // ★ 性能：墙体（obstacle）为静态数据，网格尺寸/剖面/建筑模式未变化时直接复用上次构建结果
    const gridKey = depth + 'x' + w + 'x' + h + '|' + (this.clipMode ? 1 : 0) + '|' + (this.buildingGroup ? 1 : 0)
    if (gridKey === this.lastWallGridKey) {
      return
    }
    this.lastWallGridKey = gridKey

    const matrices: T_Matrix4[] = []
    const colors: T_Color[] = []
    const dummy = new T_Object3D()
    const dx = this.dx
    const dz = this.dz

    for (let z = 0; z < depth; z++) {
      const yPos = z * dz + dz / 2
      for (let x = 0; x < w; x++) {
        const xPos = x * dx * st + (dx * st) / 2
        for (let y = 0; y < h; y++) {
          const zPos = y * dx * st + (dx * st) / 2
          const obs = obstacle?.[z]?.[x]?.[y]
          const temp = data.fire?.[z]?.[x]?.[y] || T_AMB
          const smoke = data.smoke?.[z]?.[x]?.[y] || 0

          let color: T_Color | null = null
          let draw = false

          if (obs !== undefined && obs === 1) {
            if (this.buildingGroup) continue
            if (this.clipMode && y === 0) continue
            color = new T_Color(0.72, 0.7, 0.67) // 暖米色墙体, 贴近真实建筑
            draw = true
          } else if (temp > T_AMB + 1.0) {
            draw = false
          } else if (smoke > 0.1) {
            draw = false
          }

          if (draw && color) {
            dummy.position.set(xPos, yPos, zPos)
            dummy.updateMatrix()
            matrices.push(dummy.matrix.clone())
            colors.push(color)
          }
        }
      }
    }

    // 生成墙体实例
    if (matrices.length > 0) {
      if (!this.voxelMesh || matrices.length !== this.voxelMesh.count) {
        this.clearVoxelMesh()
        const geometry = new T_BoxGeometry(dx * 0.9, dz * 0.9, dx * 0.9)
        const wallOpacity = this.buildingGroup ? 0.8 : 0.22
        const material = new T_MeshLambertMaterial({
          vertexColors: true,
          transparent: true,
          opacity: wallOpacity,
          depthWrite: false
        })
        this.voxelMesh = new T_InstancedMesh(geometry, material, matrices.length)
        this.scene.add(this.voxelMesh)
      }
      for (let i = 0; i < matrices.length; i++) {
        this.voxelMesh.setMatrixAt(i, matrices[i])
        this.voxelMesh.setColorAt(i, colors[i])
      }
      this.voxelMesh.instanceMatrix.needsUpdate = true
      if (this.voxelMesh.instanceColor) this.voxelMesh.instanceColor.needsUpdate = true
    } else if (this.voxelMesh) {
      this.clearVoxelMesh()
    }

    // 人员生成（供墙体缓存命中路径复用）
    this.buildPersonInstances(data)
  }

  // V3-4：人员改单个 InstancedMesh（1 次 draw call；颜色 = 认知等级：白未知 / 蓝已知 / 绿已采信广播）
  private buildPersonInstances(data: RenderState): void {
    const persons = data.persons
    if (!persons || persons.length === 0) {
      this.personCount = 0
      if (this.personMesh) {
        this.personMesh.count = 0
        this.personMesh.visible = false
      }
      return
    }
    const dx = this.dx
    const dz = this.dz
    const need = persons.length
    if (!this.personMesh || this.personCapacity < need || this.personGeoRadius !== dx) {
      if (this.personMesh) {
        this.scene.remove(this.personMesh)
        this.personMesh.geometry.dispose()
        this.personMesh = null
      }
      if (!this.personMaterial) this.personMaterial = new T_MeshLambertMaterial({ color: 0xffffff })
      const cap = Math.max(64, Math.ceil(need * 1.5))
      const geo = new T_SphereGeometry(dx * 0.35, 8, 8)
      const mesh = new T_InstancedMesh(geo, this.personMaterial, cap)
      mesh.instanceMatrix.setUsage(T_DynamicDrawUsage)
      mesh.frustumCulled = false
      mesh.count = 0
      this.scene.add(mesh)
      this.personMesh = mesh
      this.personCapacity = cap
      this.personGeoRadius = dx
    }
    const mesh = this.personMesh!
    const pk = Array.isArray(data.personKnowledge) ? data.personKnowledge : null
    const dummy = this.personDummy
    const color = this.personColor
    for (let i = 0; i < need; i++) {
      const p = persons[i]
      if (!p) continue
      dummy.position.set(p[0] * dx + dx / 2, p[2] * dz + dz / 2, p[1] * dx + dx / 2)
      dummy.updateMatrix()
      mesh.setMatrixAt(i, dummy.matrix)
      const kl = pk && typeof pk[i] === 'number' ? pk[i] : -1
      color.setHex(kl === 1 ? 0x3cdc78 : kl === 0 ? 0x50a0ff : 0xffffff)
      mesh.setColorAt(i, color)
    }
    mesh.count = need
    mesh.visible = true
    mesh.instanceMatrix.needsUpdate = true
    if (mesh.instanceColor) mesh.instanceColor.needsUpdate = true
    this.personCount = need
  }

  private updateFireLights(d: RenderState): void {
    const srcs = d.fireSources || []
    while (this.fireLights.length < srcs.length) {
      const l = new T_PointLight(0xff6622, 0, 40, 2) as LightWithBase
      this.scene.add(l)
      this.fireLights.push(l)
    }
    while (this.fireLights.length > srcs.length) {
      const l = this.fireLights.pop()
      if (l) this.scene.remove(l)
    }
    // ★ 火焰发光光晕: 与光源同步维护, 每个火源一个发光精灵
    const glowTex = makeGlowTexture()
    while (this.fireGlows.length < srcs.length) {
      const mat = new T_SpriteMaterial({
        map: glowTex,
        color: 0xff8833,
        transparent: true,
        blending: T_AdditiveBlending,
        depthWrite: false,
        depthTest: false
      })
      const sp = new T_Sprite(mat)
      sp.renderOrder = 1
      this.scene.add(sp)
      this.fireGlows.push(sp)
    }
    while (this.fireGlows.length > srcs.length) {
      const sp = this.fireGlows.pop()
      if (sp) {
        this.scene.remove(sp)
        sp.material.dispose()
      }
    }
    const dx = this.dx
    const dz = this.dz
    srcs.forEach((f, i) => {
      const l = this.fireLights[i]
      const fh = f.flameHeight || 2.0
      // 光源位于火焰中部
      l.position.set(f.x * dx + dx / 2, f.z * dz + dz / 2 + fh * 0.5, f.y * dx + dx / 2)
      // ★ 记录基准强度, 供逐帧火焰闪烁调制 (animate 中乘 flicker)
      l.baseIntensity = Math.min(3.0, 0.6 + (f.heatRelease || 0) / 400.0)
      l.intensity = l.baseIntensity
      // ★ 光晕精灵: 位于火焰中下部, 大小随火势
      const sp = this.fireGlows[i]
      sp.position.set(f.x * dx + dx / 2, f.z * dz + dz / 2 + fh * 0.35, f.y * dx + dx / 2)
      const gs = fh * 2.4
      sp.scale.set(gs, gs, 1)
      ;(sp.material as T_SpriteMaterial).opacity = 0.9
    })
    // 烟雾遮挡: 火源上方烟浓度 → 火焰透明度衰减
    if (srcs.length > 0 && d.smoke && d.depth) {
      const f = srcs[0]
      let s = 0
      let cnt = 0
      const zTop = Math.min(d.depth - 1, f.z + Math.ceil((f.flameHeight || 2) / dz))
      for (let zi = f.z; zi <= zTop; zi++) {
        s += d.smoke[zi]?.[f.x]?.[f.y] || 0
        cnt++
      }
      this.fireParticles.material.uniforms.uSmokeDensity.value = cnt > 0 ? Math.min(1, (s / cnt) * 4) : 0
    }
  }

  // ------------------------------------------------------------ 体积烟雾（/smokeVolume 轮询回调）
  applySmokeVolume(data: SmokeVolumeData): void {
    if (this.disposed) return
    this.volumeSmoke.update(data, this.dx, this.dz)
  }

  // ------------------------------------------------------------ 重置 / 切引擎
  resetScene(): void {
    this.clearVoxelMesh()
    if (this.buildingGroup) {
      this.scene.remove(this.buildingGroup)
      this.buildingGroup = null
      this.loadBuildingModel()
    }
    this.lastWallGridKey = null
    this.cameraFramed = false
  }

  onEngineSwitch(): void {
    // 清空渲染缓存与旧场景对象：强制按新 /state 全量重建
    this.currentData = null
    this.lastStep = -1
    this.lastGridKey = null
    this.lastWallGridKey = null
    this.cameraFramed = false
    this.clearPersonGroup()
    this.envClearGroup()
    this.clearVoxelMesh()
    this.ENV = null
    this.lastParticleStep = -1
    this.lastFireSourceKey = ''
    // 旧页 engApply 切换后立即 loadBuildingModel（从新的 API_BASE 重新拉楼体）
    this.loadBuildingModel()
  }

  // ------------------------------------------------------------ 飞行模式 / 剖面
  private handleKeyDown(e: KeyboardEvent): void {
    const tag = (e.target as HTMLElement | null)?.tagName
    if (tag === 'INPUT' || tag === 'SELECT' || tag === 'TEXTAREA') return
    const key = e.key.toLowerCase()
    if (key === 'v') {
      e.preventDefault()
      if (!this.walkMode) this.enterWalkMode()
      else this.exitWalkMode()
      return
    }
    if (key === 'c') {
      e.preventDefault()
      this.clipMode = !this.clipMode
      this.clearVoxelMesh()
      if (this.buildingSource === 'teaching-glb' && this.buildingGroup) {
        // 教学楼：剖切只隐藏外壳（外墙/屋顶/外窗），保留楼板/内墙/楼梯/家具；楼层聚焦时仍只显示该层
        this.applyTeachingVisibility()
        addLog(
          this.clipMode
            ? this.floorFocus != null
              ? `🔪 教学楼剖面：外壳隐藏，仍聚焦 F${this.floorFocus} 层`
              : '🔪 教学楼剖面：已隐藏外墙/屋顶/外窗，可观察教室/走廊/楼梯'
            : this.floorFocus != null
              ? `🏠 剖面已关闭，但仍在楼层聚焦 F${this.floorFocus}（外壳保持隐藏）`
              : '🏠 教学楼剖面关闭（外壳已恢复）',
          'info'
        )
      } else {
        if (this.buildingGroup) this.buildingGroup.visible = !this.clipMode
        addLog(
          this.clipMode
            ? this.buildingSource === 'blender-glb'
              ? '🔪 外观模型已隐藏，可观察内部人员/烟雾'
              : '🔪 剖面模式：前墙已隐藏，可观察内部烟雾'
            : '🏠 剖面模式关闭',
          'info'
        )
      }
      this.lastWallGridKey = null
      return
    }
    if (!this.walkMode) return
    switch (key) {
      case 'w':
        this.moveKeys.w = true
        break
      case 'a':
        this.moveKeys.a = true
        break
      case 's':
        this.moveKeys.s = true
        break
      case 'd':
        this.moveKeys.d = true
        break
      case ' ':
        this.moveKeys.space = true
        e.preventDefault()
        break
      case 'shift':
        this.moveKeys.shift = true
        break
    }
  }

  private handleKeyUp(e: KeyboardEvent): void {
    switch (e.key.toLowerCase()) {
      case 'w':
        this.moveKeys.w = false
        break
      case 'a':
        this.moveKeys.a = false
        break
      case 's':
        this.moveKeys.s = false
        break
      case 'd':
        this.moveKeys.d = false
        break
      case ' ':
        this.moveKeys.space = false
        break
      case 'shift':
        this.moveKeys.shift = false
        break
    }
  }

  private enterWalkMode(): void {
    this.viewTween = null
    const ctl = this.pointerLockControls
    // 从 OrbitControls 当前相机位置作为飞行起点
    ctl.getObject().position.copy(this.camera.position)
    ctl.getObject().rotation.copy(this.camera.rotation)
    ctl.lock()
    this.walkMode = true
    this.controls.enabled = false
    const crosshair = document.getElementById('crosshair')
    if (crosshair) crosshair.style.display = 'block'
    const hint = document.getElementById('walk-hint')
    if (hint) {
      hint.innerHTML =
        '飞行中: <span class="key">WASD</span> 移动 <span class="key">Space</span> 上升 <span class="key">Shift</span> 下降 <span class="key">V/ESC</span> 退出'
    }
    document.body.classList.add('walk-active')
    this.prevTime = performance.now()
    this.moveVelocity.set(0, 0, 0)
    // ★ 飞行模式：墙体半透明，便于在建筑内部穿墙观察
    this.setBuildingOpacity(0.25)
    addLog('🎮 进入飞行模式（无重力，可悬停，墙体半透明）', 'info')
  }

  private exitWalkMode(): void {
    const ctl = this.pointerLockControls
    if (ctl.isLocked) ctl.unlock()
    this.walkMode = false
    this.controls.enabled = true
    // 把飞行结束时的位置同步回 OrbitControls 的相机
    this.camera.position.copy(ctl.getObject().position)
    this.controls.target
      .copy(this.camera.position)
      .add(new T_Vector3(0, 0, -10).applyQuaternion(this.camera.quaternion))
    this.controls.update()
    const crosshair = document.getElementById('crosshair')
    if (crosshair) crosshair.style.display = 'none'
    const hint = document.getElementById('walk-hint')
    if (hint) hint.innerHTML = '按 <span class="key">V</span> 进入飞行模式'
    document.body.classList.remove('walk-active')
    this.setBuildingOpacity(1.0)
    addLog('🎮 退出飞行模式', 'info')
  }

  private setBuildingOpacity(opacity: number): void {
    if (!this.buildingGroup) return
    this.buildingGroup.traverse((obj) => {
      const mesh = obj as T_Mesh
      if (mesh.isMesh && mesh.material) {
        const mats = Array.isArray(mesh.material) ? mesh.material : [mesh.material]
        for (const mat of mats) {
          const m = mat as T_MeshStandardMaterial & {
            userData: { _origTransparent?: boolean; _origOpacity?: number }
          }
          if (opacity < 1.0) {
            if (m.userData._origTransparent === undefined) {
              m.userData._origTransparent = m.transparent
              m.userData._origOpacity = m.opacity
            }
            m.transparent = true
            m.opacity = opacity
          } else if (m.userData._origTransparent !== undefined) {
            m.transparent = m.userData._origTransparent
            m.opacity = m.userData._origOpacity ?? 1
          } else {
            m.transparent = false
            m.opacity = 1.0
          }
          m.needsUpdate = true
        }
      }
    })
  }

  // ------------------------------------------------------------ 渲染循环
  private animate = (): void => {
    if (this.disposed) return
    this.raf = requestAnimationFrame(this.animate)

    // ★ 帧间隔采样（每 1s 窗口汇报一次到 perf.ts：fps / avg / p95 / max）
    const frameNow = performance.now()
    if (this.lastFrameTs > 0 && this.frameDurations.length < 4000) {
      this.frameDurations.push(frameNow - this.lastFrameTs)
    }
    this.lastFrameTs = frameNow

    // ★ 帧率测量与体积烟雾质量自适应
    this.fpsFrames++
    const fpsTime = this.clock.getElapsedTime()
    if (fpsTime - this.fpsWindowStart >= 1.0) {
      this.currentFps = this.fpsFrames / (fpsTime - this.fpsWindowStart)
      this.fpsFrames = 0
      this.fpsWindowStart = fpsTime
      // V3-4 埋点：帧循环窗口统计 + 渲染统计（draw call / 三角面 / 点 / 显存对象数）
      reportFrameWindow(this.currentFps, this.frameDurations)
      this.frameDurations = []
      const ri = this.renderer.info
      reportRender({
        calls: ri.render.calls,
        triangles: ri.render.triangles,
        points: ri.render.points,
        lines: ri.render.lines,
        frame: ri.render.frame,
        geometries: ri.memory.geometries,
        textures: ri.memory.textures
      })
      this.volumeSmoke.applyQuality(this.currentFps)
      // ★ 动态像素比: 低帧率降分辨率提帧率, 高帧率恢复清晰度
      const targetPR = this.currentFps < 12 ? 0.75 : this.currentFps < 20 ? 1.0 : 1.25
      const curPR = this.renderer.getPixelRatio()
      if (Math.abs(curPR - targetPR) > 0.01) {
        this.renderer.setPixelRatio(Math.min(window.devicePixelRatio || 1, targetPR))
        this.resize()
      }
      // ★ 火焰粒子自适应: 低帧率减少发射
      this.fireParticles.emissionScale = this.currentFps < 12 ? 0.4 : this.currentFps < 20 ? 0.7 : 1.0
    }

    const dt = this.clock.getDelta()
    const ptime = this.clock.getElapsedTime()
    this.fireParticles.update(dt, ptime, this.camera)
    this.volumeSmoke.updateFrame(this.camera, ptime)

    // ★ 动态火光: 火焰光源逐帧闪烁脉动（低帧率冻结闪烁）
    if (this.currentFps >= 18) {
      for (let i = 0; i < this.fireLights.length; i++) {
        const l = this.fireLights[i]
        if (l.baseIntensity === undefined) continue
        const flick =
          0.78 +
          0.22 * Math.sin(ptime * 12.7 + i * 1.7) * Math.sin(ptime * 8.3 + i * 2.3) +
          0.08 * Math.sin(ptime * 31.0 + i * 5.1)
        l.intensity = Math.max(0.1, l.baseIntensity * flick)
      }
      for (let i = 0; i < this.fireGlows.length; i++) {
        const sp = this.fireGlows[i]
        const gf = 0.72 + 0.28 * Math.sin(ptime * 9.5 + i * 2.1) * Math.sin(ptime * 6.1 + i * 4.3)
        ;(sp.material as T_SpriteMaterial).opacity = Math.max(0.28, Math.min(1.0, 0.9 * gf))
      }
    }

    // ★ 飞行模式：根据按键状态更新相机位置（无重力，可悬停）
    if (this.walkMode && this.pointerLockControls.isLocked) {
      const time = performance.now()
      const delta = Math.min((time - this.prevTime) / 1000, 0.1)
      this.prevTime = time
      const damping = 6.0
      this.moveVelocity.x -= this.moveVelocity.x * damping * delta
      this.moveVelocity.z -= this.moveVelocity.z * damping * delta
      this.moveVelocity.y -= this.moveVelocity.y * damping * delta
      const speed = 15.0
      this.moveDirection.z = Number(this.moveKeys.w) - Number(this.moveKeys.s)
      this.moveDirection.x = Number(this.moveKeys.d) - Number(this.moveKeys.a)
      this.moveDirection.normalize()
      if (this.moveKeys.w || this.moveKeys.s) this.moveVelocity.z -= this.moveDirection.z * speed * delta * 10
      if (this.moveKeys.a || this.moveKeys.d) this.moveVelocity.x -= this.moveDirection.x * speed * delta * 10
      if (this.moveKeys.space) this.moveVelocity.y += speed * delta * 10
      if (this.moveKeys.shift) this.moveVelocity.y -= speed * delta * 10
      this.pointerLockControls.moveRight(-this.moveVelocity.x * delta)
      this.pointerLockControls.moveForward(-this.moveVelocity.z * delta)
      const obj = this.pointerLockControls.getObject()
      obj.position.y += this.moveVelocity.y * delta
      if (obj.position.y < 0.5) {
        obj.position.y = 0.5
        this.moveVelocity.y = 0
      }
      if (obj.position.y > 80.0) {
        obj.position.y = 80.0
        this.moveVelocity.y = 0
      }
    }

    // OrbitControls 仅在非漫游模式时更新；V3-16：先推进视角预设过渡
    if (!this.walkMode) {
      this.applyViewTween()
      this.controls.update()
    }

    // ★ 动态背景色: 简单房间白色, BIM深色
    const targetBg = this.modelMode === 'simple' ? 0xffffff : 0x111122
    this.renderer.setClearColor(targetBg, 1)
    this.scene.background = null
    this.renderer.render(this.scene, this.camera)
    if (!this.firstFrameMarked) {
      this.firstFrameMarked = true
      mark('three-first-frame')
      tryMarkTTI()
    }
  }

  getCamInfo(): StageCamInfo {
    return {
      x: this.camera.position.x,
      z: this.camera.position.z,
      yaw: this.camera.rotation.y,
      walkMode: this.walkMode,
      dx: this.dx
    }
  }

  /** 旧页 focusMainView：体素坐标 → 主视图（飞行模式直接移动相机；观察模式 OrbitControls 聚焦） */
  focusVoxel(vx: number, vy: number, floorZ: number): void {
    const targetX = vx * this.dx
    const targetZ = vy * this.dx
    const targetY = floorZ * this.dx + 2
    if (this.walkMode && this.pointerLockControls) {
      this.pointerLockControls.getObject().position.set(targetX, targetY, targetZ)
      addLog(`🎯 飞行至 (${targetX.toFixed(1)}, ${targetY.toFixed(1)}, ${targetZ.toFixed(1)})`, 'info')
    } else {
      this.viewTween = null
      this.controls.target.set(targetX, floorZ * this.dx, targetZ)
      this.camera.position.set(targetX + 15, floorZ * this.dx + 15, targetZ + 15)
      this.controls.update()
      addLog(`🎯 主视图聚焦到体素 (${vx}, ${vy}, z=${floorZ})`, 'info')
    }
  }

  setControlsEnabled(enabled: boolean): void {
    this.controls.enabled = enabled
  }

  getInfo(): StageInfo {
    const v = this.voxelMesh as T_InstancedMesh | null
    return {
      modelMode: this.modelMode,
      building: !!this.buildingGroup,
      buildingSource: this.buildingSource,
      voxel: !!this.voxelMesh,
      voxelCount: v ? v.count : 0,
      persons: this.personCount,
      fireSources: (this.currentData && this.currentData.fireSources ? this.currentData.fireSources.length : 0) || 0,
      fireLights: this.fireLights.length,
      smokeMesh: this.volumeSmoke.hasMesh(),
      smokeDims: this.volumeSmoke.getDims(),
      cameraFramed: this.cameraFramed,
      canvasW: this.canvas.clientWidth,
      canvasH: this.canvas.clientHeight
    }
  }

  /** 对外渲染句柄（供自动化脚本/离线截图直接取一帧；与旧页 window.__mason3d 同形） */
  private makeHandle(): Record<string, unknown> {
    return {
      renderer: this.renderer,
      scene: this.scene,
      camera: this.camera,
      controls: this.controls,
      buildingGroup: this.buildingGroup,
      frameScene: this.frameScene,
      setViewPreset: (p: ViewPreset): void => this.setViewPreset(p),
      setEnvRenderer: (id: string): void => this.setEnvRenderer(id),
      getEnvRenderer: (): string => this.getEnvRenderer()
    }
  }

  bindGlobalHandles(): void {
    const w = window as unknown as {
      __mason3d?: () => Record<string, unknown>
      __frameScene?: (d?: RenderState | null) => void
      __stageInfo?: () => StageInfo
    }
    w.__frameScene = this.frameScene
    w.__mason3d = () => this.makeHandle()
    // 渲染层状态快照（自动化冒烟断言：模型模式/墙体实例数/人员数/火源/体积烟雾/画布尺寸）
    w.__stageInfo = () => this.getInfo()
  }

  dispose(): void {
    if (this.disposed) return
    this.disposed = true
    cancelAnimationFrame(this.raf)
    this.ro?.disconnect()
    window.removeEventListener('resize', this.onWindowResize)
    document.removeEventListener('keydown', this.onKeyDown)
    document.removeEventListener('keyup', this.onKeyUp)
    this.controls.dispose()
    this.pointerLockControls.disconnect()
    this.fireParticles.dispose()
    this.volumeSmoke.dispose()
    this.envClearGroup()
    this.clearVoxelMesh()
    this.clearPersonGroup()
    for (const l of this.fireLights) this.scene.remove(l)
    this.fireLights = []
    for (const sp of this.fireGlows) {
      this.scene.remove(sp)
      ;(sp.material as T_SpriteMaterial).dispose()
    }
    this.fireGlows = []
    disposeGlowTexture()
    this.renderer.dispose()
    const w = window as unknown as {
      __mason3d?: unknown
      __frameScene?: unknown
      __stageInfo?: unknown
      __scene?: unknown
      __renderer?: unknown
    }
    delete w.__mason3d
    delete w.__frameScene
    delete w.__stageInfo
    delete w.__scene
    delete w.__renderer
  }
}

/** 挂载正式 3D 渲染层；返回控制句柄（setState / applySmokeVolume / setModelMode / frameScene / resetScene / onEngineSwitch / getInfo / dispose） */
export function mountStage(canvas: HTMLCanvasElement): RenderStage {
  const impl = new RenderStageImpl(canvas)
  impl.bindGlobalHandles()
  return impl
}