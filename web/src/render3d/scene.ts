/**
 * V3-0 最小 3D 场景（验证 three 从 npm 本地打包可渲染，无 unpkg 外链依赖）。
 * V3-2 会用从旧页迁出的 init3D / 渲染循环整段替换本文件。
 */
import * as THREE from 'three'

export interface StageHandle {
  dispose(): void
}

export function mountStage(canvas: HTMLCanvasElement): StageHandle {
  const renderer = new THREE.WebGLRenderer({ canvas, antialias: true })
  renderer.setPixelRatio(Math.min(window.devicePixelRatio || 1, 2))

  const scene = new THREE.Scene()
  scene.background = new THREE.Color(0x0b1220)

  const camera = new THREE.PerspectiveCamera(50, 1, 0.1, 500)
  camera.position.set(6, 5, 9)
  camera.lookAt(0, 0.5, 0)

  scene.add(new THREE.AmbientLight(0xffffff, 0.6))
  const dir = new THREE.DirectionalLight(0xffffff, 1.2)
  dir.position.set(5, 10, 7)
  scene.add(dir)

  const ground = new THREE.Mesh(
    new THREE.PlaneGeometry(24, 24),
    new THREE.MeshStandardMaterial({ color: 0x14324a, roughness: 0.95 })
  )
  ground.rotation.x = -Math.PI / 2
  scene.add(ground)
  const grid = new THREE.GridHelper(24, 24, 0x2f5a7a, 0x1c3a54)
  scene.add(grid)

  // 占位体块：V3-0 用来肉眼确认渲染循环在跑
  const box = new THREE.Mesh(
    new THREE.BoxGeometry(2.4, 1.2, 1.6),
    new THREE.MeshStandardMaterial({ color: 0x4a90d9, metalness: 0.1, roughness: 0.5 })
  )
  box.position.set(0, 0.6, 0)
  scene.add(box)

  let raf = 0
  const clock = new THREE.Clock()

  const resize = (): void => {
    const w = canvas.clientWidth || 1
    const h = canvas.clientHeight || 1
    renderer.setSize(w, h, false)
    camera.aspect = w / h
    camera.updateProjectionMatrix()
  }
  const ro = new ResizeObserver(resize)
  ro.observe(canvas)
  resize()

  const loop = (): void => {
    raf = requestAnimationFrame(loop)
    const t = clock.getElapsedTime()
    box.rotation.y = t * 0.4
    renderer.render(scene, camera)
  }
  loop()

  return {
    dispose(): void {
      cancelAnimationFrame(raf)
      ro.disconnect()
      grid.geometry.dispose()
      ground.geometry.dispose()
      ;(ground.material as THREE.Material).dispose()
      box.geometry.dispose()
      ;(box.material as THREE.Material).dispose()
      renderer.dispose()
    }
  }
}