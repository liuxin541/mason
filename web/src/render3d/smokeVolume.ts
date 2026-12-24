/**
 * 体积烟雾渲染（3D 场数据 → 2D 图集 DataTexture + Ray Marching）。
 * 逐行移植自旧页 4e（volumeVertexShader / volumeFragmentShader / VolumeSmoke）。
 */
import { BackSide as T_BackSide, BoxGeometry as T_BoxGeometry, Camera as T_Camera, ClampToEdgeWrapping as T_ClampToEdgeWrapping, Color as T_Color, DataTexture as T_DataTexture, GLSL3 as T_GLSL3, LinearFilter as T_LinearFilter, Mesh as T_Mesh, NormalBlending as T_NormalBlending, RGBAFormat as T_RGBAFormat, Scene as T_Scene, ShaderMaterial as T_ShaderMaterial, UnsignedByteType as T_UnsignedByteType, Vector3 as T_Vector3 } from 'three'
import type { SmokeVolumeData } from './types'

const volumeVertexShader = `
    out vec3 vWorldPos;
    void main() {
        vec4 wp = modelMatrix * vec4(position, 1.0);
        vWorldPos = wp.xyz;
        gl_Position = projectionMatrix * viewMatrix * wp;
    }
`

const volumeFragmentShader = `
    precision highp float;
    uniform highp sampler2D uSmokeTex;
    uniform highp sampler2D uTempTex;
    uniform float uLayerCount;    // 深度层数 dd
    uniform float uLayerHeight;   // 每层高度方向体素数 dh
    uniform vec3 uBoxHalf;        // 建筑半尺寸 (米)
    uniform vec3 uBoxCenter;      // 建筑中心世界坐标
    uniform vec3 uCameraPos;
    uniform vec3 uLightDir;
    uniform vec3 uLightColor;
    uniform vec3 uAmbientColor;
    uniform float uAbsorption;
    uniform float uScattering;
    uniform float uStepSize;
    uniform int uMaxSteps;
    uniform float uDensityThreshold;
    uniform float uTime;

    in vec3 vWorldPos;
    out vec4 outFragColor;

    vec2 rayBoxIntersect(vec3 ro, vec3 rd, vec3 bmin, vec3 bmax) {
        vec3 invR = 1.0 / rd;
        vec3 t0 = (bmin - ro) * invR;
        vec3 t1 = (bmax - ro) * invR;
        vec3 tmin = min(t0, t1);
        vec3 tmax = max(t0, t1);
        float tN = max(max(tmin.x, tmin.y), tmin.z);
        float tF = min(min(tmax.x, tmax.y), tmax.z);
        return vec2(tN, tF);
    }

    float hgPhase(float cosT, float g) {
        float g2 = g * g;
        return (1.0 - g2) / (4.0 * 3.14159265 * pow(1.0 + g2 - 2.0 * g * cosT, 1.5));
    }

    // 3D采样: uvw=(X归一化, 水平深度y归一化, 垂直楼层z归一化) → 2D图集
    // 数据布局: i = z_idx*(dh*dw) + y_idx*dw + x_idx, atlasW=dw, atlasH=dh*dd
    // v = (z_idx*dh + y_idx)/(dh*dd) = (uvw.z*dd + uvw.y)/dd
    float sampleField(sampler2D tex, vec3 uvw) {
        vec2 auv = vec2(uvw.x, (uvw.z * uLayerCount + uvw.y) / uLayerCount);
        return texture(tex, auv).r;
    }

    // ★ 3D Value Noise: 用于烟雾湍流扰动, 产生翻滚/脉动效果
    float hash31(vec3 p) {
        p = fract(p * vec3(443.8975, 397.2973, 491.1871));
        p += dot(p, p.yxz + 19.19);
        return fract((p.x + p.y) * p.z);
    }
    float vnoise(vec3 p) {
        vec3 i = floor(p);
        vec3 f = fract(p);
        f = f * f * (3.0 - 2.0 * f);  // smoothstep
        float n000 = hash31(i);
        float n100 = hash31(i + vec3(1,0,0));
        float n010 = hash31(i + vec3(0,1,0));
        float n110 = hash31(i + vec3(1,1,0));
        float n001 = hash31(i + vec3(0,0,1));
        float n101 = hash31(i + vec3(1,0,1));
        float n011 = hash31(i + vec3(0,1,1));
        float n111 = hash31(i + vec3(1,1,1));
        return mix(
            mix(mix(n000, n100, f.x), mix(n010, n110, f.x), f.y),
            mix(mix(n001, n101, f.x), mix(n011, n111, f.x), f.y),
            f.z
        );
    }
    float fbm(vec3 p) {
        float v = 0.0;
        float a = 0.5;
        // ★ 性能：3 层噪声（原 4 层），每步 ALU 成本 -25%
        for (int i = 0; i < 3; i++) {
            v += a * vnoise(p);
            p *= 2.0;
            a *= 0.5;
        }
        return v;
    }

    void main() {
        vec3 ro = vWorldPos - uBoxCenter;
        // ★ 光线方向: 从远面朝相机方向步进 (BackSide 远面 → 穿过体积 → 相机)
        vec3 rd = normalize(uCameraPos - vWorldPos);

        vec2 tHit = rayBoxIntersect(ro, rd, -uBoxHalf, uBoxHalf);
        if (tHit.x > tHit.y) discard;

        float tStart = max(tHit.x, 0.0);
        float tEnd = tHit.y;

        vec3 accumColor = vec3(0.0);
        float accumAlpha = 0.0;

        for (int i = 0; i < 256; i++) {
            if (i >= uMaxSteps) break;
            float t = tStart + float(i) * uStepSize;
            if (t > tEnd) break;

            vec3 sp = ro + rd * t;
            vec3 p = sp / uBoxHalf;
            // 建筑坐标 → 3D场坐标: uvw=(X, 深度, 高度)
            vec3 uvw = vec3(p.x, p.z, p.y) * 0.5 + 0.5;

            // ★ 湍流扰动: 用FBM噪声扰动采样坐标, 产生烟雾翻滚/脉动效果
            // 扰动强度随高度增加(上部烟雾更弥散), 随时间脉动
            float heightFactor = smoothstep(0.0, 1.0, uvw.z);  // 越高扰动越大
            float pulse = 0.7 + 0.3 * sin(uTime * 1.5 + uvw.y * 6.28);  // 脉动
            vec3 noiseCoord = uvw * vec3(8.0, 8.0, 6.0) + vec3(0.0, 0.0, uTime * 0.3);
            float turb = fbm(noiseCoord) - 0.5;  // [-0.5, 0.5]
            vec3 uvwDistorted = uvw + turb * 0.04 * (0.5 + heightFactor) * pulse;
            uvwDistorted = clamp(uvwDistorted, 0.0, 1.0);

            float density = sampleField(uSmokeTex, uvwDistorted);
            // ★ 噪声调制密度: 让烟雾有浓淡不均的湍流纹理
            float densityNoise = fbm(uvw * vec3(12.0, 12.0, 8.0) + vec3(uTime * 0.2));
            density *= (0.6 + 0.4 * densityNoise);
            if (density < uDensityThreshold) continue;

            float temp = 293.15 + sampleField(uTempTex, uvw) * 880.0;
            float excessT = max(0.0, temp - 293.15);

            // === 真实火灾烟雾颜色 (暖灰棕: 不完全燃烧碳颗粒, 参考FDS Smokeview) ===
            // 低密度: 暖灰白(被环境光照亮) → 高密度: 深棕黑(遮挡光线)
            vec3 smokeColor = mix(vec3(0.56, 0.53, 0.49), vec3(0.10, 0.085, 0.07), smoothstep(0.0, 0.55, density));
            // 中密度带一点棕褐色调, 模拟未燃尽碳烟
            smokeColor = mix(smokeColor, vec3(0.30, 0.24, 0.19), smoothstep(0.25, 0.75, density) * 0.35);
            // 高温烟雾带橙红色(被火焰照亮/自身高温)
            float heatGlow = smoothstep(350.0, 700.0, excessT);
            smokeColor = mix(smokeColor, vec3(0.55, 0.25, 0.08), heatGlow * 0.6);

            // === 光照: 主方向光散射 (Henyey-Greenstein) ===
            float lightTrans = exp(-density * uAbsorption * 0.7);
            float cosT = dot(rd, uLightDir);
            float phase = hgPhase(cosT, 0.62);  // 前向散射增强: 光从光源方向穿过时烟雾更亮
            // 各向同性项(背光柔和)
            float phaseIso = 0.05 + 0.1 * density;

            vec3 scatterL = uLightColor * lightTrans * (phase * uScattering + phaseIso);

            // === 多层散射近似: 内部烟雾被周围高温照亮, 增加体积光感 ===
            // 用当前密度+温度做自发光增强, 模拟多次散射造成的"内亮外暗"
            float multiScatter = density * (1.0 - lightTrans) * 0.8;
            vec3 ambientL = uAmbientColor * (0.2 + multiScatter) * uScattering;

            // === 火焰发光 (高温区强烈自发光, 照亮周围烟雾, 探出窗户的火焰更亮) ===
            float flameGlow = smoothstep(350.0, 800.0, excessT);
            float flameCore = smoothstep(600.0, 1000.0, excessT);
            // 火焰颜色: 外焰橙红, 内焰黄白
            vec3 flameColor = mix(vec3(1.0, 0.45, 0.1), vec3(1.0, 0.85, 0.3), flameCore);
            vec3 emissive = flameColor * flameGlow * (0.5 + density * 0.6 + flameCore * 0.8);
            // 火焰对周围烟雾的照亮(距离衰减近似)
            float fireLight = flameGlow * (1.0 - density * 0.2) * 0.7;

            vec3 totalLight = scatterL + ambientL + emissive + vec3(1.0, 0.4, 0.1) * fireLight;
            vec3 color = smokeColor * totalLight + emissive * (0.6 + flameCore * 0.4);  // 火焰发光叠加

            // === Beer-Lambert 累积 ===
            // ★ 浓烟羽流增强: 中低层(z<0.75)烟雾大幅增强不透明度, 让从窗户冒出的浓烟柱状更明显
            float plumeBoost = 1.0;
            if (uvw.z < 0.75 && density > 0.03) {
                // 离建筑边缘越近(羽流区), 增强越多; 浓度越高增强越多
                float edgeDist = min(min(uvw.x, 1.0-uvw.x), min(uvw.y, 1.0-uvw.y));
                float edgeFactor = smoothstep(0.0, 0.3, edgeDist);  // 边缘0, 中心1
                plumeBoost = 1.0 + 1.2 * (1.0 - uvw.z / 0.75) * (0.5 + 0.5 * density) * (1.0 - edgeFactor * 0.5);
            }
            float absorp = density * uAbsorption * uStepSize * plumeBoost;
            float alpha = 1.0 - exp(-absorp);

            accumColor += (1.0 - accumAlpha) * color * alpha;
            accumAlpha += (1.0 - accumAlpha) * alpha;

            if (accumAlpha > 0.97) break;
        }

        if (accumAlpha < 0.01) discard;
        outFragColor = vec4(accumColor, accumAlpha);
    }
`

/** 体积烟雾（旧页 VolumeSmoke） */
export class VolumeSmoke {
  private mesh: T_Mesh | null = null
  private smokeTex: T_DataTexture | null = null
  private tempTex: T_DataTexture | null = null
  private material: T_ShaderMaterial | null = null
  private dims = { w: 0, h: 0, d: 0 }
  private baseStep = 0.3

  constructor(private readonly scene: T_Scene) {}

  /** 从 /smokeVolume 数据创建或更新纹理 */
  update(data: SmokeVolumeData | null, dx: number, dz: number): void {
    if (!data || !data.smoke || !data.temp) return
    const stride = data.stride || 1
    const dw = Math.ceil(data.width / stride)
    const dh = Math.ceil(data.height / stride)
    const dd = Math.ceil(data.depth / stride)
    const need = dw * dh * dd
    if (data.smoke.length < need || data.temp.length < need) return
    // ★ 2D 图集: 每高度层一行 (dw x dh*dd), 后端扁平化顺序可直接复用
    const atlasW = dw
    const atlasH = dh * dd
    const smokeArr = new Uint8Array(atlasW * atlasH * 4)
    const tempArr = new Uint8Array(atlasW * atlasH * 4)
    for (let i = 0; i < need; i++) {
      const s = Math.max(0, Math.min(1, data.smoke[i] || 0))
      smokeArr[i * 4] = Math.round(s * 255)
      const t = Math.max(293.15, data.temp[i] || 0)
      tempArr[i * 4] = Math.round(Math.min(1, (t - 293.15) / 880.0) * 255)
    }

    // 首次创建或尺寸变化
    if (!this.mesh || this.dims.w !== dw || this.dims.h !== dh || this.dims.d !== dd) {
      this.dispose()
      this.dims = { w: dw, h: dh, d: dd }

      this.smokeTex = new T_DataTexture(smokeArr, atlasW, atlasH, T_RGBAFormat)
      this.smokeTex.type = T_UnsignedByteType
      this.smokeTex.minFilter = T_LinearFilter
      this.smokeTex.magFilter = T_LinearFilter
      this.smokeTex.wrapS = T_ClampToEdgeWrapping
      this.smokeTex.wrapT = T_ClampToEdgeWrapping
      this.smokeTex.needsUpdate = true

      this.tempTex = new T_DataTexture(tempArr, atlasW, atlasH, T_RGBAFormat)
      this.tempTex.type = T_UnsignedByteType
      this.tempTex.minFilter = T_LinearFilter
      this.tempTex.magFilter = T_LinearFilter
      this.tempTex.wrapS = T_ClampToEdgeWrapping
      this.tempTex.wrapT = T_ClampToEdgeWrapping
      this.tempTex.needsUpdate = true

      // 容器: 尺寸 = 原始网格尺寸 × 体素尺寸 (data.width是原始尺寸, 非降采样)
      const boxW = data.width * dx
      const boxH = data.depth * dz
      const boxD = data.height * dx
      // ★ 步长按体积包围盒对角线推导，而不是写死 0.3 m：
      //   保证 96 步覆盖全盒。
      const boxDiag = Math.sqrt(boxW * boxW + boxH * boxH + boxD * boxD)
      this.baseStep = Math.max(0.15, boxDiag / 96)
      const geo = new T_BoxGeometry(boxW, boxH, boxD)
      geo.translate(boxW / 2, boxH / 2, boxD / 2)

      this.material = new T_ShaderMaterial({
        vertexShader: volumeVertexShader,
        fragmentShader: volumeFragmentShader,
        glslVersion: T_GLSL3,
        uniforms: {
          uSmokeTex: { value: this.smokeTex },
          uTempTex: { value: this.tempTex },
          uLayerCount: { value: dd },
          uLayerHeight: { value: dh },
          uBoxHalf: { value: new T_Vector3(boxW / 2, boxH / 2, boxD / 2) },
          uBoxCenter: { value: new T_Vector3(boxW / 2, boxH / 2, boxD / 2) },
          uCameraPos: { value: new T_Vector3() },
          uLightDir: { value: new T_Vector3(0.3, 0.9, 0.2).normalize() },
          uLightColor: { value: new T_Color(0.95, 0.9, 0.8) },
          uAmbientColor: { value: new T_Color(0.15, 0.15, 0.18) },
          uAbsorption: { value: 16.0 }, // 吸收略降: 烟雾更通透
          uScattering: { value: 6.5 }, // 散射增强: 体积光感更明显
          // ★ 步长 = 包围盒对角线/96，低帧率时按倍率放大、步数同步减少
          uStepSize: { value: this.baseStep },
          uMaxSteps: { value: 96 },
          uDensityThreshold: { value: 0.003 },
          uTime: { value: 0 }
        },
        transparent: true,
        side: T_BackSide,
        depthWrite: false,
        depthTest: false, // 禁用深度测试, 确保烟雾不被建筑阻挡
        blending: T_NormalBlending
      })

      this.mesh = new T_Mesh(geo, this.material)
      this.mesh.frustumCulled = false
      this.mesh.renderOrder = 2
      this.scene.add(this.mesh)
    } else {
      // 更新纹理数据
      const sImg = this.smokeTex!.image as unknown as { data: Uint8Array }
      sImg.data.set(smokeArr)
      this.smokeTex!.needsUpdate = true
      const tImg = this.tempTex!.image as unknown as { data: Uint8Array }
      tImg.data.set(tempArr)
      this.tempTex!.needsUpdate = true
    }
  }

  updateFrame(camera: T_Camera, time: number): void {
    if (!this.material) return
    ;(this.material.uniforms.uCameraPos.value as T_Vector3).copy(camera.position)
    this.material.uniforms.uTime.value = time
  }

  /** ★ 帧率自适应降级：操作卡顿时自动减少光线步进（GPU 负载随步数线性下降） */
  applyQuality(fps: number): void {
    if (!this.material || fps < 0) return
    const u = this.material.uniforms
    const b = this.baseStep || 0.3
    if (fps < 12) {
      u.uMaxSteps.value = 24
      u.uStepSize.value = b * 4.0
      u.uDensityThreshold.value = 0.01
    } else if (fps < 18) {
      u.uMaxSteps.value = 32
      u.uStepSize.value = b * 3.0
      u.uDensityThreshold.value = 0.008
    } else if (fps < 30) {
      u.uMaxSteps.value = 48
      u.uStepSize.value = b * 2.0
      u.uDensityThreshold.value = 0.005
    } else {
      u.uMaxSteps.value = 96
      u.uStepSize.value = b
      u.uDensityThreshold.value = 0.003
    }
  }

  setVisible(v: boolean): void {
    if (this.mesh) this.mesh.visible = v
  }

  /** 是否已创建体积烟雾网格（自动化冒烟断言用） */
  hasMesh(): boolean {
    return !!this.mesh
  }

  /** 当前纹理尺寸（自动化冒烟断言用） */
  getDims(): { w: number; h: number; d: number } {
    return { ...this.dims }
  }

  dispose(): void {
    if (this.mesh) {
      this.scene.remove(this.mesh)
      this.mesh.geometry.dispose()
      this.material?.dispose()
      this.smokeTex?.dispose()
      this.tempTex?.dispose()
      this.mesh = null
      this.material = null
      this.smokeTex = null
      this.tempTex = null
    }
  }
}