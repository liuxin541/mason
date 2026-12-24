/** 3D 渲染层的数据契约（对应 /state、/smokeVolume、/environment 中渲染用到的字段） */

export interface FireSource {
  x: number
  y: number
  z: number
  flameHeight?: number
  heatRelease?: number
}

export type Field3D = number[][][]

export interface RenderState {
  step?: number
  width?: number
  height?: number
  depth?: number
  stride?: number
  voxelSize?: number
  obstacle?: Field3D
  fire?: Field3D
  smoke?: Field3D
  persons?: number[][]
  personKnowledge?: number[]
  fireSources?: FireSource[]
  floorSlabs?: number[]
  terminated?: boolean
  [k: string]: unknown
}

export interface SmokeVolumeData {
  width: number
  height: number
  depth: number
  stride?: number
  smoke: number[]
  temp: number[]
}

export interface EnvSolid {
  kind?: string
  polygonXY?: number[]
  baseZ?: number
  heightM?: number
}

export interface EnvContract {
  schema?: string
  component?: { id?: string }
  source?: string
  warnings?: string[]
  world?: {
    scale?: { cellSizeM?: number; voxelsPerSimCell?: number } | null
    originOffset?: number[]
  }
  grid?: {
    nx?: number
    ny?: number
    cellSizeM?: number
    obstacles?: number[][]
    exits?: { x: number; y: number; [k: string]: unknown }[]
    obstacleCount?: number
  }
  geometry?: {
    solids?: EnvSolid[]
    solidCount?: number
    solidsTruncated?: boolean
  }
  render?: {
    modelAvailable?: boolean
    modelUrl?: string
  }
}

/** 旧页常量：环境温度 / 最高温（K） */
export const T_AMB = 293.15
export const T_MAX_HOT = 1273.15