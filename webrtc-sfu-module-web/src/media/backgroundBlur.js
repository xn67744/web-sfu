/**
 * Client-side person background effects (blur / virtual background).
 * Camera → MediaPipe selfie segmentation → canvas composite → publish track.
 * SFU only forwards the result; it does not run this pipeline.
 */

import { FilesetResolver, ImageSegmenter } from '@mediapipe/tasks-vision'

/** @typedef {'blur'|'virtual'} EffectMode */

const base = () => {
	const b = import.meta.env.BASE_URL || '/'
	return b.endsWith('/') ? b : b + '/'
}

let segmenterPromise = null
/** Shared ImageSegmenter requires strictly increasing timestamps across all pipelines. */
let lastSegmentTs = 0

function nextSegmentTs() {
	const t = Math.max(lastSegmentTs + 1, Math.floor(performance.now()))
	lastSegmentTs = t
	return t
}

function loadSegmenter() {
	if (!segmenterPromise) {
		segmenterPromise = (async () => {
			const root = base() + 'mediapipe/wasm'
			const model = base() + 'mediapipe/selfie_segmenter.tflite'
			const vision = await FilesetResolver.forVisionTasks(root)
			const opts = {
				runningMode: 'VIDEO',
				// Confidence mask = person probability; more stable than category mask polarity.
				outputCategoryMask: false,
				outputConfidenceMasks: true
			}
			try {
				return await ImageSegmenter.createFromOptions(vision, {
					baseOptions: { modelAssetPath: model, delegate: 'GPU' },
					...opts
				})
			}
			catch (e) {
				return ImageSegmenter.createFromOptions(vision, {
					baseOptions: { modelAssetPath: model, delegate: 'CPU' },
					...opts
				})
			}
		})().catch(err => {
			segmenterPromise = null
			throw err
		})
	}
	return segmenterPromise
}

/** Built-in virtual backgrounds drawn on canvas (no external image files). */
export const VIRTUAL_BACKGROUNDS = {
	office: { label: '办公', paint: paintOffice },
	sunset: { label: '晚霞', paint: paintSunset },
	studio: { label: '影棚', paint: paintStudio },
	forest: { label: '绿意', paint: paintForest }
}

function paintOffice(ctx, w, h) {
	const g = ctx.createLinearGradient(0, 0, 0, h)
	g.addColorStop(0, '#d8dee6')
	g.addColorStop(0.55, '#c5ced8')
	g.addColorStop(1, '#9aa8b5')
	ctx.fillStyle = g
	ctx.fillRect(0, 0, w, h)
	ctx.fillStyle = 'rgba(255,255,255,0.35)'
	ctx.fillRect(0, 0, w, h * 0.12)
	ctx.fillStyle = 'rgba(60,80,100,0.15)'
	for (let x = 40; x < w; x += 90) {
		ctx.fillRect(x, h * 0.2, 4, h * 0.55)
	}
	ctx.fillStyle = 'rgba(40,50,60,0.2)'
	ctx.fillRect(0, h * 0.78, w, h * 0.22)
}

function paintSunset(ctx, w, h) {
	const g = ctx.createLinearGradient(0, 0, 0, h)
	g.addColorStop(0, '#1b2a4a')
	g.addColorStop(0.45, '#c45c3e')
	g.addColorStop(0.7, '#e8a05a')
	g.addColorStop(1, '#3a2a28')
	ctx.fillStyle = g
	ctx.fillRect(0, 0, w, h)
	ctx.beginPath()
	ctx.fillStyle = 'rgba(255,220,140,0.85)'
	ctx.arc(w * 0.72, h * 0.38, Math.min(w, h) * 0.08, 0, Math.PI * 2)
	ctx.fill()
}

function paintStudio(ctx, w, h) {
	const g = ctx.createRadialGradient(w * 0.5, h * 0.35, 20, w * 0.5, h * 0.5, Math.max(w, h) * 0.7)
	g.addColorStop(0, '#4a5568')
	g.addColorStop(0.55, '#2d3748')
	g.addColorStop(1, '#1a202c')
	ctx.fillStyle = g
	ctx.fillRect(0, 0, w, h)
}

function paintForest(ctx, w, h) {
	const g = ctx.createLinearGradient(0, 0, 0, h)
	g.addColorStop(0, '#87b5a2')
	g.addColorStop(0.4, '#3d7a5c')
	g.addColorStop(1, '#1e3d2f')
	ctx.fillStyle = g
	ctx.fillRect(0, 0, w, h)
	ctx.fillStyle = 'rgba(20,60,40,0.35)'
	for (let i = 0; i < 8; i++) {
		const x = (w / 8) * i + 10
		ctx.beginPath()
		ctx.moveTo(x, h)
		ctx.lineTo(x + 30, h * 0.35)
		ctx.lineTo(x + 60, h)
		ctx.fill()
	}
}

/**
 * @typedef {object} EffectOptions
 * @property {EffectMode} [mode='blur']
 * @property {string} [virtualKey='office']
 * @property {number} [strength=14]
 * @property {number} [fps=24]
 */

export class BackgroundBlurPipeline {
	/**
	 * @param {EffectOptions} [options]
	 */
	constructor(options = {}) {
		this.mode = options.mode === 'virtual' ? 'virtual' : 'blur'
		this.virtualKey = options.virtualKey || 'office'
		this.strength = options.strength == null ? 14 : options.strength
		this.fps = options.fps == null ? 24 : options.fps
		this._video = null
		this._canvas = null
		this._ctx = null
		this._maskCanvas = null
		this._maskCtx = null
		this._bgCanvas = null
		this._bgCtx = null
		this._personCanvas = null
		this._personCtx = null
		this._stream = null
		this._running = false
		this._raf = 0
		this._segmenter = null
		this._gen = 0
		this._errorLogged = false
		this._busy = false
	}

	get stream() {
		return this._stream
	}

	get track() {
		const tracks = this._stream && this._stream.getVideoTracks()
		return tracks && tracks[0] ? tracks[0] : null
	}

	/**
	 * @param {MediaStreamTrack} inputTrack
	 * @returns {Promise<MediaStream>}
	 */
	async start(inputTrack) {
		if (!inputTrack || inputTrack.kind !== 'video') {
			throw new Error('background effect needs a video track')
		}
		await this.stop()
		this._segmenter = await loadSegmenter()
		this._video = document.createElement('video')
		this._video.playsInline = true
		this._video.muted = true
		this._video.srcObject = new MediaStream([inputTrack])
		await this._video.play()
		// Wait for dimensions.
		for (let i = 0; i < 30 && (!this._video.videoWidth || !this._video.videoHeight); i++) {
			await new Promise(r => setTimeout(r, 50))
		}

		const w = this._video.videoWidth || 640
		const h = this._video.videoHeight || 480
		this._canvas = document.createElement('canvas')
		this._canvas.width = w
		this._canvas.height = h
		this._ctx = this._canvas.getContext('2d', { willReadFrequently: false })
		this._maskCanvas = document.createElement('canvas')
		this._maskCanvas.width = w
		this._maskCanvas.height = h
		this._maskCtx = this._maskCanvas.getContext('2d', { willReadFrequently: true })
		this._bgCanvas = document.createElement('canvas')
		this._bgCanvas.width = w
		this._bgCanvas.height = h
		this._bgCtx = this._bgCanvas.getContext('2d')
		this._personCanvas = document.createElement('canvas')
		this._personCanvas.width = w
		this._personCanvas.height = h
		this._personCtx = this._personCanvas.getContext('2d')

		this._paintBackground(w, h)
		this._stream = this._canvas.captureStream(this.fps)
		const out = this.track
		if (out) {
			out.contentHint = 'motion'
		}
		this._gen++
		this._running = true
		this._errorLogged = false
		this._busy = false
		this._loop()
		return this._stream
	}

	_paintBackground(w, h) {
		if (this.mode === 'virtual') {
			const preset = VIRTUAL_BACKGROUNDS[this.virtualKey] || VIRTUAL_BACKGROUNDS.office
			preset.paint(this._bgCtx, w, h)
		}
	}

	_loop() {
		if (!this._running) {
			return
		}
		this._raf = requestAnimationFrame(() => {
			if (!this._running) {
				return
			}
			// Skip overlapping ticks so timestamps stay ordered on the shared graph.
			if (this._busy) {
				this._loop()
				return
			}
			this._busy = true
			try {
				this._tick()
			}
			catch (e) {
				if (!this._errorLogged) {
					this._errorLogged = true
					console.warn('[bg-effect]', e)
				}
				if (this._running && this._ctx && this._video) {
					try {
						this._ctx.drawImage(this._video, 0, 0)
					}
					catch (ignore) {
						// canvas may already be torn down
					}
				}
			}
			finally {
				this._busy = false
				this._loop()
			}
		})
	}

	_tick() {
		const gen = this._gen
		if (!this._running || !this._video || this._video.readyState < 2) {
			return
		}
		const w = this._video.videoWidth
		const h = this._video.videoHeight
		if (!w || !h) {
			return
		}
		if (this._canvas.width !== w || this._canvas.height !== h) {
			this._canvas.width = w
			this._canvas.height = h
			this._bgCanvas.width = w
			this._bgCanvas.height = h
			this._personCanvas.width = w
			this._personCanvas.height = h
			this._paintBackground(w, h)
		}

		const ts = nextSegmentTs()
		const result = this._segmenter.segmentForVideo(this._video, ts)
		const confMasks = result && result.confidenceMasks
		if (gen !== this._gen || !this._running) {
			if (confMasks) {
				confMasks.forEach(m => m.close())
			}
			return
		}
		const mask = confMasks && confMasks[0]
		if (!mask) {
			this._ctx.drawImage(this._video, 0, 0, w, h)
			return
		}

		const mw = mask.width
		const mh = mask.height
		if (this._maskCanvas.width !== mw || this._maskCanvas.height !== mh) {
			this._maskCanvas.width = mw
			this._maskCanvas.height = mh
		}

		// Float confidence in [0,1]: higher = more likely person (selfie_segmenter).
		const data = mask.getAsFloat32Array()
		const img = this._maskCtx.createImageData(mw, mh)
		for (let i = 0; i < data.length; i++) {
			// Soft edge: map 0.3..0.7 → 0..255
			const c = data[i]
			const a = c <= 0.3 ? 0 : c >= 0.7 ? 255 : Math.round(((c - 0.3) / 0.4) * 255)
			const o = i * 4
			img.data[o] = 255
			img.data[o + 1] = 255
			img.data[o + 2] = 255
			img.data[o + 3] = a
		}
		this._maskCtx.putImageData(img, 0, 0)
		confMasks.forEach(m => m.close())

		if (this.mode === 'blur') {
			this._bgCtx.filter = `blur(${Math.max(4, this.strength)}px)`
			this._bgCtx.drawImage(this._video, 0, 0, w, h)
			this._bgCtx.filter = 'none'
		}
		else {
			// Keep virtual bg painted; only repaint if size changed (handled above).
		}

		// Composite: virtual/blurred background, then sharp person.
		this._personCtx.clearRect(0, 0, w, h)
		this._personCtx.globalCompositeOperation = 'source-over'
		this._personCtx.drawImage(this._video, 0, 0, w, h)
		this._personCtx.globalCompositeOperation = 'destination-in'
		this._personCtx.drawImage(this._maskCanvas, 0, 0, w, h)
		this._personCtx.globalCompositeOperation = 'source-over'

		this._ctx.drawImage(this._bgCanvas, 0, 0, w, h)
		this._ctx.drawImage(this._personCanvas, 0, 0, w, h)
	}

	async stop() {
		this._gen++
		this._running = false
		this._busy = false
		if (this._raf) {
			cancelAnimationFrame(this._raf)
			this._raf = 0
		}
		if (this._stream) {
			this._stream.getTracks().forEach(t => t.stop())
			this._stream = null
		}
		if (this._video) {
			this._video.pause()
			this._video.srcObject = null
			this._video = null
		}
		this._canvas = null
		this._ctx = null
		this._maskCanvas = null
		this._maskCtx = null
		this._bgCanvas = null
		this._bgCtx = null
		this._personCanvas = null
		this._personCtx = null
		this._segmenter = null
	}
}

export async function disposeBackgroundBlurModels() {
	if (!segmenterPromise) {
		return
	}
	try {
		const s = await segmenterPromise
		if (s && s.close) {
			s.close()
		}
	}
	catch (e) {
		// ignore
	}
	segmenterPromise = null
}
