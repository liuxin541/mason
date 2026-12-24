/**
 * 火焰渲染：GPU 粒子系统（Shader）+ 温度色映射 + 火光光晕纹理。
 * 逐行移植自旧页 4c/4b（fireVertexShader / fireFragmentShader / FireParticleSystem / temperatureToColor / makeGlowTexture）。
 */
import { BufferAttribute as T_BufferAttribute, BufferGeometry as T_BufferGeometry, Camera as T_Camera, CanvasTexture as T_CanvasTexture, Color as T_Color, NormalBlending as T_NormalBlending, Points as T_Points, Scene as T_Scene, ShaderMaterial as T_ShaderMaterial, Vector3 as T_Vector3 } from 'three'
import { T_AMB, T_MAX_HOT, type FireSource, type Field3D } from './types'

const fireVertexShader = `
    attribute float aLife;      // 0~1 剩余生命比例
    attribute float aSeed;      // 随机种子 0~1
    attribute float aSize;      // 基础大小
    uniform float uTime;
    uniform float uFlameHeight;
    uniform vec3  uFirePos;
    varying float vLife;
    varying float vSeed;

    // 增强湍流噪声: 三层 sin 叠加, 模拟火焰摇曳翻滚 (低频摇摆+高频抖动)
    vec3 noise3(vec3 p) {
        vec3 n = vec3(
            sin(p.y*3.0 + p.z*2.0 + uTime*2.5),
            sin(p.x*3.1 + p.z*2.6 + uTime*2.1),
            sin(p.x*2.4 + p.y*3.2 + uTime*2.8)
        ) * 0.55;
        n += vec3(
            sin(p.y*6.5 + p.x*5.0 + uTime*4.2),
            sin(p.z*6.2 + p.x*4.5 + uTime*3.8),
            sin(p.x*5.6 + p.y*6.4 + uTime*4.6)
        ) * 0.28;
        n += vec3(
            sin(p.y*12.0 + p.z*9.0 + uTime*7.0),
            sin(p.x*11.0 + p.z*10.0 + uTime*6.2),
            sin(p.x*10.0 + p.y*12.5 + uTime*7.5)
        ) * 0.14;
        return n;
    }

    void main() {
        vLife = aLife;
        vSeed = aSeed;
        float t = 1.0 - aLife;  // 0=出生(底), 1=死亡(顶)
        // 垂直上升: 底部加速上升, 顶部略微减速, 形成火舌
        float h = t * uFlameHeight * (1.0 - 0.10 * t);
        vec3 pos = position;
        pos.y += h;
        // 湍流偏移: 底部小顶部大 (火舌摇曳), 时间+种子驱动
        vec3 turb = noise3(pos * 1.8 + aSeed * 13.0) * (0.15 + t * 0.85);
        pos.xz += turb.xz * 0.45;
        // 火焰形状: 根部窄, 中上部略微膨胀, 尖端收拢 (真实火舌轮廓)
        float shape = 0.35 + t * 0.62;
        pos.xz *= shape;
        float tip = smoothstep(0.60, 1.0, t);
        pos.xz *= 1.0 - tip * 0.38;

        vec4 mvPosition = modelViewMatrix * vec4(pos, 1.0);
        // 粒子尺寸: 底部小, 中部最大, 顶部收小; 双频强闪烁
        float sizeCurve = 0.65 + 0.75 * sin(t * 3.14159);
        float flicker = 0.82 + 0.16 * sin(uTime * 13.0 + aSeed * 60.0)
                              + 0.10 * sin(uTime * 27.0 + aSeed * 31.0);
        gl_PointSize = aSize * sizeCurve * flicker * (200.0 / -mvPosition.z);
        gl_Position = projectionMatrix * mvPosition;
    }
`

const fireFragmentShader = `
    uniform float uSmokeDensity;
    varying float vLife;
    varying float vSeed;
    void main() {
        vec2 uv = gl_PointCoord - 0.5;
        float dist = length(uv);
        if (dist > 0.5) discard;
        // 径向软边: 中心亮, 边缘渐隐 (火焰发光感)
        float radial = smoothstep(0.5, 0.08, dist);
        // t = 1-生命: 0=底部出生, 1=顶部
        float t = 1.0 - vLife;
        // ★ 真实火焰颜色: 底部白黄高温内核 → 橙黄 → 橙红 → 顶部暗红熄灭
        vec3 core   = vec3(1.00, 0.96, 0.80);
        vec3 orange = vec3(1.00, 0.60, 0.18);
        vec3 red    = vec3(0.92, 0.30, 0.06);
        vec3 dark   = vec3(0.48, 0.11, 0.02);
        vec3 col;
        if (t < 0.28) {
            col = mix(core, orange, t / 0.28);
        } else if (t < 0.62) {
            col = mix(orange, red, (t - 0.28) / 0.34);
        } else {
            col = mix(red, dark, (t - 0.62) / 0.38);
        }
        // 顶部渐隐: 火舌尖端熄灭, 而非变成灰烟 (烟雾交给体积渲染)
        float topFade = 1.0 - smoothstep(0.68, 1.0, t);
        // 边缘比中心暗, 增强火苗立体感
        float edgeDark = mix(1.0, 0.5, smoothstep(0.0, 0.4, dist));
        // 中心内核更亮 (高温发光)
        col *= (1.0 + smoothstep(0.16, 0.0, dist) * 0.35);
        float alpha = radial * topFade * edgeDark;
        // 浓烟遮挡火焰
        alpha *= (1.0 - uSmokeDensity * 0.85);
        gl_FragColor = vec4(col, alpha);
    }
`

/** 温度(K) → RGB 颜色（旧页 4. 温度颜色映射） */
export function temperatureToColor(temp: number): T_Color {
  if (temp < T_AMB) return new T_Color(0x000000)
  if (temp < 373.15) {
    const t = (temp - T_AMB) / (373.15 - T_AMB)
    const r = Math.floor(80 * t) / 255
    return new T_Color(r, 0, 0)
  } else if (temp < 573.15) {
    const t = (temp - 373.15) / (573.15 - 373.15)
    const r = (80 + 175 * t) / 255
    const g = (20 * t) / 255
    return new T_Color(r, g, 0)
  } else if (temp < 773.15) {
    const t = (temp - 573.15) / (773.15 - 573.15)
    const g = (20 + 235 * t) / 255
    return new T_Color(1, g, 0)
  } else if (temp < 1073.15) {
    const t = (temp - 773.15) / (1073.15 - 773.15)
    const b = (80 * t) / 255
    return new T_Color(1, 1, b)
  }
  return new T_Color(1, 1, 1)
}

let fireGlowTexture: T_CanvasTexture | null = null

/** 火焰光晕径向渐变纹理 (白黄核心 → 橙 → 透明边缘) */
export function makeGlowTexture(): T_CanvasTexture {
  if (fireGlowTexture) return fireGlowTexture
  const c = document.createElement('canvas')
  c.width = c.height = 128
  const g = c.getContext('2d') as CanvasRenderingContext2D
  const grad = g.createRadialGradient(64, 64, 0, 64, 64, 64)
  grad.addColorStop(0.0, 'rgba(255, 220, 150, 1.0)')
  grad.addColorStop(0.25, 'rgba(255, 160, 60, 0.60)')
  grad.addColorStop(0.55, 'rgba(255, 90, 25, 0.22)')
  grad.addColorStop(1.0, 'rgba(255, 40, 10, 0.0)')
  g.fillStyle = grad
  g.fillRect(0, 0, 128, 128)
  fireGlowTexture = new T_CanvasTexture(c)
  return fireGlowTexture
}

export function disposeGlowTexture(): void {
  if (fireGlowTexture) {
    fireGlowTexture.dispose()
    fireGlowTexture = null
  }
}

interface SourceRuntime {
  pos: T_Vector3
  flameHeight: number
  emissionRate: number
  accumulator: number
}

/** GPU 火焰粒子系统（旧页 FireParticleSystem） */
export class FireParticleSystem {
  readonly material: T_ShaderMaterial
  emissionScale = 1.0
  private readonly points: T_Points
  private readonly positions: Float32Array
  private readonly life: Float32Array
  private readonly seed: Float32Array
  private readonly size: Float32Array
  private activeCount = 0
  private sources: SourceRuntime[] = []

  constructor(
    private readonly scene: T_Scene,
    private readonly maxParticles = 5000
  ) {
    const geo = new T_BufferGeometry()
    this.positions = new Float32Array(maxParticles * 3)
    this.life = new Float32Array(maxParticles)
    this.seed = new Float32Array(maxParticles)
    this.size = new Float32Array(maxParticles)
    geo.setAttribute('position', new T_BufferAttribute(this.positions, 3))
    geo.setAttribute('aLife', new T_BufferAttribute(this.life, 1))
    geo.setAttribute('aSeed', new T_BufferAttribute(this.seed, 1))
    geo.setAttribute('aSize', new T_BufferAttribute(this.size, 1))
    geo.setDrawRange(0, 0)

    this.material = new T_ShaderMaterial({
      vertexShader: fireVertexShader,
      fragmentShader: fireFragmentShader,
      uniforms: {
        uTime: { value: 0 },
        uFlameHeight: { value: 2.0 },
        uFirePos: { value: new T_Vector3(0, 0, 0) },
        uSmokeDensity: { value: 0.0 }
      },
      transparent: true,
      blending: T_NormalBlending,
      depthWrite: false,
      depthTest: true
    })

    this.points = new T_Points(geo, this.material)
    this.points.frustumCulled = false
    scene.add(this.points)
  }

  updateSources(
    fireSources: FireSource[] | undefined,
    dx: number,
    dz: number,
    fireData: Field3D | null,
    stride?: number
  ): void {
    const st = stride || 1
    const srcs: SourceRuntime[] = (fireSources || []).map((f) => ({
      pos: new T_Vector3(f.x * dx + dx / 2, f.z * dz + dz / 2, f.y * dx + dx / 2),
      flameHeight: f.flameHeight || 2.0,
      emissionRate: Math.min(60, 10 + (f.heatRelease || 0) * 0.1),
      accumulator: 0
    }))
    // ★ 次级火源: 温度场高温体素(火焰蔓延区域)也发射粒子
    if (fireData && fireData.length) {
      const depth = fireData.length
      const w = (fireData[0] || []).length
      const h = fireData[0]?.[0] ? fireData[0][0].length : 0
      if (w && h) {
        const thresh = T_AMB + 0.25 * (T_MAX_HOT - T_AMB)
        const baseFh = (fireSources && fireSources[0] && fireSources[0].flameHeight) || 2.0
        const spread: { t: number; x: number; y: number; z: number }[] = []
        for (let z = 0; z < depth; z++) {
          const layer = fireData[z]
          if (!layer) continue
          for (let x = 0; x < w; x++) {
            const row = layer[x]
            if (!row) continue
            for (let y = 0; y < h; y++) {
              const t = row[y] || 0
              if (t > thresh) spread.push({ t, x, y, z })
            }
          }
        }
        // 按温度取前 50 个, 控制粒子总量
        spread.sort((a, b) => b.t - a.t)
        const cap = Math.min(spread.length, 50)
        for (let i = 0; i < cap; i++) {
          const s = spread[i]
          srcs.push({
            pos: new T_Vector3(
              s.x * dx * st + (dx * st) / 2,
              s.z * dz + dz / 2,
              s.y * dx * st + (dx * st) / 2
            ),
            flameHeight: baseFh * 0.6,
            emissionRate: Math.min(15, 5 + (s.t - T_AMB) * 0.008),
            accumulator: 0
          })
        }
      }
    }
    this.sources = srcs
  }

  private emit(dt: number): void {
    const scale = this.emissionScale
    for (const src of this.sources) {
      src.accumulator += src.emissionRate * scale * dt
      const toEmit = Math.floor(src.accumulator)
      src.accumulator -= toEmit
      for (let i = 0; i < toEmit; i++) {
        if (this.activeCount >= this.maxParticles) return
        const idx = this.activeCount++
        // 在火源底部小圆盘内随机分布 (绝对世界坐标)
        const angle = Math.random() * Math.PI * 2
        const r = Math.random() * 0.3
        this.positions[idx * 3] = src.pos.x + Math.cos(angle) * r
        this.positions[idx * 3 + 1] = src.pos.y + Math.random() * 0.1
        this.positions[idx * 3 + 2] = src.pos.z + Math.sin(angle) * r
        this.life[idx] = 1.0
        this.seed[idx] = Math.random()
        this.size[idx] = 12 + Math.random() * 8
      }
    }
  }

  update(dt: number, time: number, camera: T_Camera): void {
    // LOD: 相机远离时降低发射率
    let scale = 1.0
    if (camera && this.sources.length > 0) {
      let dist = Infinity
      for (const src of this.sources) dist = Math.min(dist, src.pos.distanceTo(camera.position))
      if (dist > 25) scale = 0.3
    }
    if (this.activeCount >= this.maxParticles * 0.9) scale *= 0.5
    this.emissionScale = scale

    this.emit(dt)
    // 生命衰减
    const decay = dt * 1.2 // 粒子寿命 ~0.83s
    for (let i = 0; i < this.activeCount; i++) {
      this.life[i] -= decay
    }
    // 死亡粒子压缩到末尾
    let writeIdx = 0
    for (let i = 0; i < this.activeCount; i++) {
      if (this.life[i] > 0) {
        if (writeIdx !== i) {
          this.positions[writeIdx * 3] = this.positions[i * 3]
          this.positions[writeIdx * 3 + 1] = this.positions[i * 3 + 1]
          this.positions[writeIdx * 3 + 2] = this.positions[i * 3 + 2]
          this.life[writeIdx] = this.life[i]
          this.seed[writeIdx] = this.seed[i]
          this.size[writeIdx] = this.size[i]
        }
        writeIdx++
      }
    }
    this.activeCount = writeIdx
    const geo = this.points.geometry
    geo.setDrawRange(0, this.activeCount)
    geo.attributes.position.needsUpdate = true
    geo.attributes.aLife.needsUpdate = true
    geo.attributes.aSeed.needsUpdate = true
    geo.attributes.aSize.needsUpdate = true

    // 更新 uniform (取第一个火源, 多火源时可扩展为实例化)
    if (this.sources.length > 0) {
      ;(this.material.uniforms.uFirePos.value as T_Vector3).copy(this.sources[0].pos)
      this.material.uniforms.uFlameHeight.value = this.sources[0].flameHeight
    }
    this.material.uniforms.uTime.value = time
  }

  dispose(): void {
    this.scene.remove(this.points)
    this.points.geometry.dispose()
    this.material.dispose()
  }
}