/**
 * Voice Changer, JS side: adds a real voice button to Discord's call controls bar.
 *
 * Discord builds the bar from the `useControlsButtons` hook, which returns a list of button
 * descriptors ({ key, type, render, width, height, x, y }). We add one more, made from Discord's own
 * Soundboard button (same look and press animation) with a person-speaking icon, and lay the row out
 * again so six buttons fit. Tapping it opens the voice panel.
 */

import { getModuleWithImportedPath } from '@valenced/discord/utils/modules/finders'
import { callNativeMethod, callNativeMethodSync } from '@valenced/modules/native'
import { after, instead } from '@valenced/patcher'
import { React, ReactNative } from '@valenced/react'

const HOOK_PATH = 'modules/voice_panel/native/controls/useControlsButtons.tsx'
const SOUNDBOARD_PATH = 'modules/voice_panel/native/controls/buttons/VoicePanelSoundboardButton.tsx'
const OUR_KEY = 'connected-voicechanger'
const BLURPLE = '#5865F2'

const cleanups: Array<() => unknown> = []
let reportedButton = false
let soundboardExports: any

function isActive(): boolean {
	try {
		return callNativeMethodSync('jaxman.voicechanger.isActive', []) === true
	} catch {
		return false
	}
}

function openPanel() {
	callNativeMethod('jaxman.voicechanger.openPanel', []).catch(() => {})
}

/** Adds our button before "disconnect" and spreads the row evenly over the same width. */
function addButton(list: any) {
	if (!Array.isArray(list)) return list
	const soundboard = list.find(b => b?.key === 'connected-soundboard')
	if (!soundboard || list.some(b => b?.key === OUR_KEY)) return list

	const ours = {
		...soundboard,
		key: OUR_KEY,
		render: (...args: any[]) => {
			const el: any = soundboard.render(...args)
			if (!React.isValidElement(el)) return el
			// Usually render() returns <SoundboardButton ...>: flag it so our patch restyles its output.
			// If it already returned the finished button, restyle it right here.
			const type: any = (el as any).type
			const isSoundboard = type === soundboardExports?.default || type?.name === 'SoundboardButton'
			return isSoundboard ? React.cloneElement(el, { vcVoiceChanger: true }) : restyle(el)
		},
	}
	const out = [...list]
	const hangup = out.findIndex(b => b?.key === 'connected-disconnect')
	out.splice(hangup < 0 ? out.length : hangup, 0, ours)

	const xs = list.map(b => b.x).filter((x: any) => typeof x === 'number')
	if (xs.length === list.length) {
		const min = Math.min(...xs)
		const max = Math.max(...xs)
		for (let i = 0; i < out.length; i++) out[i] = { ...out[i], x: min + ((max - min) * i) / (out.length - 1) }
	}

	if (!reportedButton) {
		reportedButton = true
		callNativeMethod('jaxman.voicechanger.nativeButton', [true]).catch(() => {})
	}
	return out
}

/**
 * Person speaking: head and shoulders with three little lines coming from the mouth.
 * Drawn from plain views at Discord's 24px icon size so it matches the other call bar icons.
 */
function SpeakerIcon({ color }: { color: string }) {
	const View = ReactNative.View
	const box = (style: object) => React.createElement(View, { style: { position: 'absolute', backgroundColor: color, ...style } })
	const line = (top: number, deg: number) =>
		box({ left: 15.5, top, width: 6.5, height: 2.2, borderRadius: 1.1, transform: [{ rotate: `${deg}deg` }] })
	return React.createElement(
		View,
		{ style: { width: 24, height: 24 } },
		box({ left: 3, top: 2.5, width: 10, height: 10, borderRadius: 5 }), // head
		box({ left: 0.5, top: 14, width: 15, height: 9, borderTopLeftRadius: 7.5, borderTopRightRadius: 7.5, borderBottomLeftRadius: 2, borderBottomRightRadius: 2 }), // shoulders
		line(3.5, -35), // three lines from the mouth
		line(7.4, 0),
		line(11.3, 35),
	)
}

/** Turns a rendered Soundboard button into the voice button: our icon, label and action. */
function restyle(result: any) {
	if (!React.isValidElement(result)) return result
	const props: any = result.props
	const kids = React.Children.toArray(props.children)
	const active = isActive()
	const newKids = kids.map((kid: any, i) => {
		// The last child holds the icon; swap its icon and keep its container and styling.
		if (i !== kids.length - 1 || !React.isValidElement(kid)) return kid
		const iconEl: any = React.Children.toArray((kid.props as any).children)[0]
		const color = active ? BLURPLE : (iconEl?.props?.color ?? '#dcdcdf')
		return React.cloneElement(kid as any, {}, React.createElement(SpeakerIcon, { color }))
	})
	return React.cloneElement(
		result as any,
		{ onPress: openPanel, accessibilityLabel: 'Voice changer', accessibilityHint: 'Opens voices and effects' },
		...newKids,
	)
}

export default plugin({
	start() {
		cleanups.push(
			getModuleWithImportedPath(HOOK_PATH, (exports: any) => {
				cleanups.push(after(exports, 'default', addButton))
			}) as unknown as () => unknown,
		)
		cleanups.push(
			getModuleWithImportedPath(SOUNDBOARD_PATH, (exports: any) => {
				soundboardExports = exports
				cleanups.push(
					instead(exports, 'default', function (this: any, args: any[], original: any) {
						const result = original.apply(this, args)
						return args?.[0]?.vcVoiceChanger ? restyle(result) : result
					}),
				)
			}) as unknown as () => unknown,
		)
	},
	stop() {
		for (const c of cleanups.splice(0)) {
			try {
				c()
			} catch {}
		}
		callNativeMethod('jaxman.voicechanger.nativeButton', [false]).catch(() => {})
	},
})

declare module '@valenced/modules/native' {
	export interface NativeMethods {
		'jaxman.voicechanger.status': [args: [], returnValue: Record<string, unknown>]
		'jaxman.voicechanger.isActive': [args: [], returnValue: boolean]
		'jaxman.voicechanger.openPanel': [args: [], returnValue: string]
		'jaxman.voicechanger.nativeButton': [args: [on: boolean], returnValue: string]
	}
}
