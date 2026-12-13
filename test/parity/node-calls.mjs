// Calls every ring-client-api method with a recording fake REST client and prints each request.
import { Subject } from 'rxjs'
import { RingCamera } from './node_modules/ring-client-api/lib/ring-camera.js'
import { RingChime } from './node_modules/ring-client-api/lib/ring-chime.js'
import { RingIntercom } from './node_modules/ring-client-api/lib/ring-intercom.js'
import { Location } from './node_modules/ring-client-api/lib/location.js'
import { RingDevice } from './node_modules/ring-client-api/lib/ring-device.js'
import { RingApi } from './node_modules/ring-client-api/lib/api.js'

let current = 'setup'
const out = []
const canned = (url) => {
  if (url.includes('ring_devices')) return { doorbots: [], chimes: [], authorized_doorbots: [], stickup_cams: [], base_stations: [], beams_bridges: [], other: [] }
  if (url.includes('devices/v1/locations')) return { user_locations: [{ location_id: 'loc1', name: 'Home' }] }
  if (url.includes('/health')) return { device_health: {} }
  if (url.includes('disable_redirect')) return { url: 'u' }
  if (url.includes('liveview/start')) return { sdp: 'answer' }
  if (url.includes('clap/tickets')) return { assets: [], host: 'h', ticket: 't' }
  if (url.includes('ringtones')) return { audios: [] }
  if (url.includes('mode/location')) return { mode: 'home' }
  return Object.assign(Buffer.from('x'), { responseTimestamp: 1, timeMillis: 1 })
}
const restClient = {
  onSession: new Subject(),
  onRefreshTokenUpdated: new Subject(),
  baseSessionMetadata: { api_version: 11, device_model: 'ring-client-api' },
  async request(o) {
    out.push({ name: current, method: o.method || 'GET', url: o.url, body: o.json ?? null })
    return canned(o.url)
  },
}
async function call(name, fn) {
  current = name
  try { await fn() } catch (e) { out.push({ name, error: String(e.message).slice(0, 80) }) }
}

const cam = new RingCamera({ id: 111, kind: 'doorbell_v3', description: 'Cam', location_id: 'loc1', led_status: 'off',
  siren_status: { seconds_remaining: 0 }, settings: { chime_settings: { enable: true, type: 1 }, sheila_settings: {}, motion_detection_enabled: true },
  alerts: { connection: 'online' }, health: {} }, true, restClient, false)
await new Promise((r) => setTimeout(r, 50))
await call('cam.setLight', () => cam.setLight(true))
await call('cam.setSiren', () => cam.setSiren(false))
await call('cam.setSettings', () => cam.setSettings({ motion_detection_enabled: false }))
await call('cam.setDeviceSettings', () => cam.setDeviceSettings({ motion_settings: { x: 1 } }))
await call('cam.getDeviceSettings', () => cam.getDeviceSettings())
await call('cam.setInHomeDoorbell', () => cam.setInHomeDoorbell(false))
await call('cam.getHealth', () => cam.getHealth())
await call('cam.getEvents', () => cam.getEvents({ limit: 10, kind: 'ding', olderThanId: 'abc' }))
await call('cam.videoSearch', () => cam.videoSearch({ dateFrom: 1000, dateTo: 2000, order: 'desc' }))
await call('cam.getPeriodicalFootage', () => cam.getPeriodicalFootage({ startAtMs: 1000, endAtMs: 2000 }))
await call('cam.getRecordingUrl', () => cam.getRecordingUrl('999', { transcoded: false }))
await call('cam.getRecordingUrlTranscoded', () => cam.getRecordingUrl('999', { transcoded: true }))
await call('cam.getNextSnapshot', () => cam.getNextSnapshot({ afterMs: 5, maxWaitMs: 6, force: true, uuid: 'abc:1' }))
await call('cam.getSnapshotByUuid', () => cam.getSnapshotByUuid('abc:2'))
await call('cam.subscribeToDingEvents', () => cam.subscribeToDingEvents())
await call('cam.unsubscribeFromDingEvents', () => cam.unsubscribeFromDingEvents())
await call('cam.subscribeToMotionEvents', () => cam.subscribeToMotionEvents())
await call('cam.unsubscribeFromMotionEvents', () => cam.unsubscribeFromMotionEvents())
const simple = cam.createSimpleWebRtcSession()
await call('simple.start', () => simple.start('offer'))
await call('simple.activateCameraSpeaker', () => simple.activateCameraSpeaker())
await call('simple.end', () => simple.end())

const chime = new RingChime({ id: 222, kind: 'chime_pro', description: 'Chime', location_id: 'loc1', settings: { volume: 5 } }, restClient)
await call('chime.getRingtones', () => chime.getRingtones())
await call('chime.playSound', () => chime.playSound('ding'))
await call('chime.snooze', () => chime.snooze(30))
await call('chime.clearSnooze', () => chime.clearSnooze())
await call('chime.updateChime', () => chime.updateChime({ settings: { volume: 3, ding_audio_id: 'a' } }))
await call('chime.setVolume', () => chime.setVolume(4))
await call('chime.getHealth', () => chime.getHealth())
await call('chime.setNightlightEnabled', () => chime.setNightlightEnabled(true))

const ic = new RingIntercom({ id: 333, kind: 'intercom_handset_audio', description: 'Ic', location_id: 'loc1', subscribed: true, alerts: {} }, restClient)
await call('intercom.unlock', () => ic.unlock())
await call('intercom.subscribeToDingEvents', () => ic.subscribeToDingEvents())
await call('intercom.unsubscribeFromDingEvents', () => ic.unsubscribeFromDingEvents())

const loc = new Location({ location_id: 'loc1', name: 'Home' }, [], [], [], { hasHubs: true, hasAlarmBaseStation: true }, restClient)
await call('loc.getHistory', () => loc.getHistory({ limit: 5 }))
await call('loc.getCameraEvents', () => loc.getCameraEvents({ limit: 3 }))
await call('loc.getAccountMonitoringStatus', () => loc.getAccountMonitoringStatus())
await call('loc.getLocationMode', () => loc.getLocationMode())
await call('loc.setLocationMode', () => loc.setLocationMode('away'))
await call('loc.disableLocationModes', () => loc.disableLocationModes())
await call('loc.enableLocationModes', () => loc.enableLocationModes())
await call('loc.getLocationModeSettings', () => loc.getLocationModeSettings())
await call('loc.setLocationModeSettings', () => loc.setLocationModeSettings({ a: 1 }))
await call('loc.getLocationModeSharing', () => loc.getLocationModeSharing())
await call('loc.setLocationModeSharing', () => loc.setLocationModeSharing(true))
await call('loc.setLightGroup', () => loc.setLightGroup('g1', true, 30))
await call('loc.createConnection', () => loc.createConnection())
loc.assets = [{ kind: 'base_station_v1', uuid: 'asset1' }]
await call('loc.triggerBurglarAlarm', () => loc.triggerBurglarAlarm())
await call('loc.triggerFireAlarm', () => loc.triggerFireAlarm())
loc.getConnection = async () => ({ send: (s) => out.push({ name: current, method: 'WS', url: 'hub', body: JSON.parse(s) }) })
const dev = new RingDevice({ zid: 'z1', deviceType: 'security-keypad', volume: 0.5, categoryId: 1 }, loc, 'asset1')
await call('device.setVolume', () => dev.setVolume(0.3))
await call('device.sendCommand', () => dev.sendCommand('security-panel.sound-siren'))
await call('device.setInfo', () => dev.setInfo({ device: { v1: { on: true, level: 0.5 } } }))

const api = new RingApi({ refreshToken: 'x' }, restClient)
await call('api.getProfile', () => api.getProfile())
await call('api.fetchRingDevices', () => api.fetchRingDevices())
await call('api.fetchRawLocations', () => api.fetchRawLocations())
await call('api.fetchAmazonKeyLocks', () => api.fetchAmazonKeyLocks())
console.log(JSON.stringify(out))
process.exit(0)
