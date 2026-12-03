/**
 * Voice Changer, JS side.
 *
 * TEST BUILD: looks at Discord's call bar while it runs (no decompiling), so the next version can
 * add a real Discord button to it. It loads the call bar modules by their source paths, watches what
 * they return, and sends a short text report to the native side, shown in the voice button's debug box.
 */

import { callNativeMethod } from '@valenced/modules/native'
import { getModuleWithImportedPath } from '@valenced/discord/utils/modules/finders'
import { instead } from '@valenced/patcher'

const PATHS: Record<string, string> = {
	hook: 'modules/voice_panel/native/controls/useControlsButtons.tsx',
	row: 'modules/voice_panel/native/controls/VoicePanelVoiceControlsButtons.tsx',
	controls: 'modules/voice_panel/native/controls/VoicePanelVoiceControls.tsx',
	soundboard: 'modules/voice_panel/native/controls/buttons/VoicePanelSoundboardButton.tsx',
	iconButton: 'modules/voice_panel/native/shared/VoicePanelIconButton.tsx',
}

const report: Record<string, string[]> = {}
const cleanups: Array<() => unknown> = []
let sendTimer: ReturnType<typeof setTimeout> | undefined

function note(section: string, line: string) {
	const list = (report[section] ??= [])
	if (list.length >= 12 || list.includes(line)) return
	list.push(line)
	clearTimeout(sendTimer)
	sendTimer = setTimeout(send, 400)
}

function send() {
	const text = Object.entries(report)
		.map(([k, lines]) => `## ${k}\n${lines.join('\n')}`)
		.join('\n\n')
	callNativeMethod('jaxman.voicechanger.jsReport', [text]).catch(() => {})
}

function typeName(t: any): string {
	if (typeof t === 'string') return t
	if (!t) return String(t)
	return t.displayName || t.name || t.type?.displayName || t.type?.name || t.render?.name || typeof t
}

/** A short, readable shape of any value (keys, types, element names), never the full data. */
function describe(v: any, depth = 3): string {
	if (v === null || v === undefined) return String(v)
	const t = typeof v
	if (t === 'string') return JSON.stringify(v.length > 30 ? `${v.slice(0, 30)}…` : v)
	if (t === 'number' || t === 'boolean') return String(v)
	if (t === 'function') return `fn ${v.name || 'anon'}(${v.length})`
	if (t === 'symbol') return String(v)
	if (depth <= 0) return Array.isArray(v) ? `[${v.length}]` : '{…}'
	if (Array.isArray(v)) return `[${v.length}: ${v.slice(0, 7).map(x => describe(x, depth - 1)).join(', ')}]`
	if (v.$$typeof && 'props' in v) {
		const props = v.props ?? {}
		const keys = Object.keys(props).filter(k => k !== 'children')
		const kids = props.children
		const kidText = kids === undefined ? '' : ` kids=${describe(kids, depth - 1)}`
		return `<${typeName(v.type)} ${keys.slice(0, 10).map(k => `${k}=${describe(props[k], 0)}`).join(' ')}${kidText}>`
	}
	const keys = Object.keys(v)
	return `{${keys.slice(0, 10).map(k => `${k}: ${describe(v[k], depth - 1)}`).join(', ')}${keys.length > 10 ? ', …' : ''}}`
}

/** Wraps a function export (or a memo/forwardRef component) and records calls. */
function watch(section: string, parent: any, key: string, label: string, max = 3) {
	let calls = 0
	cleanups.push(
		instead(parent, key, function (this: any, args: any[], original: any) {
			const result = original.apply(this, args)
			if (calls++ < max) {
				note(section, `${label} args: ${describe(args, 2)}`)
				note(section, `${label} returns: ${describe(result, 4)}`)
			}
			return result
		}),
	)
}

function inspect(section: string, path: string) {
	cleanups.push(
		getModuleWithImportedPath(path, (exports: any) => {
			const keys = Object.keys(exports ?? {})
			note(section, `exports: ${keys.map(k => `${k}=${describe(exports[k], 0)}`).join(', ')}`)
			for (const k of keys) {
				const exp = exports[k]
				if (typeof exp === 'function') watch(section, exports, k, k)
				else if (exp && typeof exp.type === 'function') watch(section, exp, 'type', `${k}.type (memo)`)
				else if (exp && typeof exp.render === 'function') watch(section, exp, 'render', `${k}.render (forwardRef)`)
			}
		}) as unknown as () => unknown,
	)
}

export default plugin({
	start() {
		console.log('[VoiceChanger] JS started, inspecting call bar')
		for (const [section, path] of Object.entries(PATHS)) {
			try {
				inspect(section, path)
			} catch (e) {
				note(section, `error: ${String(e)}`)
			}
		}
		note('status', 'JS inspector running. Join a call and open the call screen.')
	},
	stop() {
		for (const c of cleanups.splice(0)) {
			try {
				c()
			} catch {}
		}
	},
})

declare module '@valenced/modules/native' {
	export interface NativeMethods {
		'jaxman.voicechanger.status': [args: [], returnValue: Record<string, unknown>]
		'jaxman.voicechanger.jsReport': [args: [text: string], returnValue: string]
	}
}
