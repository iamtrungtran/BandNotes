import device from '@system.device'
import { classifyScreenMode } from './storeCore'

const _root = typeof globalThis !== 'undefined' ? globalThis : {}

export function detectScreenMode(callback) {
  if (typeof callback !== 'function') return
  if (_root.__bandnotesScreenMode) {
    callback(_root.__bandnotesScreenMode)
    return
  }
  try {
    device.getInfo({
      success: info => {
        const mode = classifyScreenMode(info)
        _root.__bandnotesScreenMode = mode
        callback(mode)
      },
      fail: () => {
        callback('pill')
      }
    })
  } catch (e) {
    callback('pill')
  }
}
