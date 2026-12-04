/**
 * Voice Changer, JS side. Every screen is built from Discord's own components (Design), and the
 * voice button lives inside Discord's real call controls bar.
 *
 * The native side (Kotlin + C) owns the voice engine and settings; these sheets read its state and
 * call it through the Valenced bridge.
 */

import { ActionSheetActionCreators, AlertActionCreators, ToastActionCreators } from '@valenced/discord/actions'
import { Design } from '@valenced/discord/design'
import { getModuleWithImportedPath } from '@valenced/discord/utils/modules/finders'
import { BottomSheet } from '@valenced/externals/gorhom'
import { Clipboard } from '@valenced/externals/react-native-clipboard'
import { callNativeMethod, callNativeMethodSync } from '@valenced/modules/native'
import { after, instead } from '@valenced/patcher'
import { React, ReactNative } from '@valenced/react'

const ID = 'jaxman.voicechanger'
const h = React.createElement as any
const D: any = Design

// ------------------------------------------------------------------ bridge

type Music = { state: string; title: string; positionMs: number; durationMs: number; volume: number; error: string }
type VcState = {
	preset: number
	title: string
	extras: string
	pitchTweak: number
	formantTweak: number
	distortion: number
	volume: number
	robot: boolean
	baseRobot: boolean
	monitor: boolean
	voices: string[]
	main: number[]
	more: number[]
	presets: { name: string; active: boolean }[]
	music: Music
}

const call = (name: string, args: any[] = []): any => {
	try {
		return callNativeMethodSync(`${ID}.${name}` as any, args as any)
	} catch (e) {
		console.log(`[VoiceChanger] ${name} failed: ${e}`)
		return ''
	}
}

function readState(): VcState | null {
	try {
		return JSON.parse(call('state'))
	} catch {
		return null
	}
}

/** Live state for a sheet: re-reads after every action and twice a second (for music progress). */
function useVc(): [VcState | null, () => void] {
	const [s, set] = React.useState(readState)
	const refresh = React.useCallback(() => set(readState()), [])
	React.useEffect(() => {
		const t = setInterval(refresh, 500)
		return () => clearInterval(t)
	}, [refresh])
	return [s, refresh]
}

function toast(text: string) {
	try {
		;(ToastActionCreators as any).open('voice-changer-toast', { text })
	} catch {}
}

const open = (component: any, key: string) =>
	(ActionSheetActionCreators as any).openLazy(Promise.resolve({ default: component }), key, {}, 'stack')

// ------------------------------------------------------------------ shared bits

function SliderCard(props: {
	label: string
	valueText: string
	value: number
	min: number
	max: number
	step: number
	onChange: (v: number) => void
}) {
	return h(
		D.Card,
		null,
		h(
			ReactNative.View,
			{ style: { flexDirection: 'row', justifyContent: 'space-between', alignItems: 'center' } },
			h(D.Text, { variant: 'text-md/medium' }, props.label),
			h(D.Text, { variant: 'text-md/normal', color: 'text-muted' }, props.valueText),
		),
		// The slider gets its own row so its knob never sits on the label.
		h(
			ReactNative.View,
			{ style: { marginTop: 12, height: 36, justifyContent: 'center' } },
			h(D.Slider, {
				value: props.value,
				minimumValue: props.min,
				maximumValue: props.max,
				step: props.step,
				onValueChange: props.onChange,
			}),
		),
	)
}

/**
 * A Discord action sheet. Content goes in the bottom-sheet library's own scroll view so long lists
 * (like all the voices) scroll instead of running off the screen.
 */
const Sheet = (title: string, subtitle: string | undefined, ...children: any[]) => {
	const Scroll: any = (BottomSheet as any)?.BottomSheetScrollView ?? ReactNative.ScrollView
	return h(
		D.ActionSheet,
		{ scrollable: true, startExpanded: true },
		h(
			Scroll,
			{ contentContainerStyle: { paddingBottom: 48 }, showsVerticalScrollIndicator: false },
			h(D.BottomSheetTitleHeader, { title, subtitle }),
			h(D.Stack, { spacing: 16 }, ...children),
		),
	)
}

// ------------------------------------------------------------------ sheets

function MainSheet() {
	const [s, refresh] = useVc()
	if (!s) return Sheet('Voice changer', 'Not ready yet. Join a call and try again.')
	return Sheet(
		'Voice changer',
		s.extras ? `${s.title} · ${s.extras}` : s.title,
		h(
			D.TableRowGroup,
			null,
			h(D.TableRow, {
				label: 'Voice',
				subLabel: s.preset === 0 ? 'Off' : s.voices[s.preset],
				arrow: true,
				onPress: () => open(VoiceSheet, 'voice-changer-voices'),
			}),
			h(D.TableSwitchRow, {
				label: 'Hear yourself',
				subLabel: 'Plays your changed voice in your headphones',
				value: s.monitor,
				onValueChange: (on: boolean) => {
					const err = call('setMonitor', [on])
					if (err) toast(err)
					refresh()
				},
			}),
		),
		h(
			D.TableRowGroup,
			null,
			h(D.TableRow, {
				label: 'Fine-tune',
				subLabel: s.extras || 'Pitch, voice size, distortion, volume, robot',
				arrow: true,
				onPress: () => open(FineTuneSheet, 'voice-changer-fine'),
			}),
			h(D.TableRow, {
				label: 'Play into call',
				subLabel: s.music.state !== 'Idle' ? `♪ ${s.music.title}` : 'Play a song from your phone to everyone',
				arrow: true,
				onPress: () => open(MusicSheet, 'voice-changer-music'),
			}),
			h(D.TableRow, {
				label: 'My presets',
				subLabel: s.presets.length ? `${s.presets.length} saved` : 'Save and share your own voices',
				arrow: true,
				onPress: () => open(PresetsSheet, 'voice-changer-presets'),
			}),
		),
		h(D.Button, {
			text: 'Reset to normal voice',
			variant: 'secondary',
			onPress: () => {
				call('reset')
				refresh()
			},
		}),
	)
}

/** Every voice, in two Discord radio lists. */
function VoiceSheet() {
	const [s, refresh] = useVc()
	if (!s) return Sheet('Voice', undefined)
	const pick = (v: number) => {
		call('setPreset', [v])
		refresh()
	}
	const more = s.more.filter(i => i !== 0)
	return Sheet(
		'Voice',
		s.extras ? `${s.title} · ${s.extras}` : s.title,
		h(
			D.TableRadioGroup,
			{ title: 'Voices', value: s.main.includes(s.preset) ? s.preset : -1, onChange: pick },
			...s.main.map(i => h(D.TableRadioRow, { key: `v${i}`, label: s.voices[i], value: i })),
		),
		h(
			D.TableRadioGroup,
			{ title: 'More voices', value: more.includes(s.preset) ? s.preset : -1, onChange: pick },
			...more.map(i => h(D.TableRadioRow, { key: `m${i}`, label: s.voices[i], value: i })),
		),
	)
}

function FineTuneSheet() {
	const [s, refresh] = useVc()
	if (!s) return Sheet('Fine-tune', undefined)
	const tweak = (what: string, v: number | boolean) => {
		call('setTweak', [what, v])
		refresh()
	}
	const size = -s.formantTweak // right = bigger-sounding person
	return Sheet(
		'Fine-tune',
		`Adds to ${s.title}`,
		h(SliderCard, {
			label: 'Pitch',
			valueText: s.pitchTweak === 0 ? '0' : `${s.pitchTweak > 0 ? '+' : ''}${s.pitchTweak.toFixed(1)}`,
			value: s.pitchTweak,
			min: -12,
			max: 12,
			step: 0.5,
			onChange: (v: number) => tweak('pitch', v),
		}),
		h(SliderCard, {
			label: 'Voice size',
			valueText: size === 0 ? 'normal' : size > 0 ? `bigger ${Math.round(size)}%` : `smaller ${Math.round(-size)}%`,
			value: size,
			min: -40,
			max: 40,
			step: 1,
			onChange: (v: number) => tweak('formant', -v),
		}),
		h(SliderCard, {
			label: 'Distortion',
			valueText: `${Math.round(s.distortion * 100)}%`,
			value: Math.round(s.distortion * 100),
			min: 0,
			max: 100,
			step: 1,
			onChange: (v: number) => tweak('distortion', v / 100),
		}),
		h(SliderCard, {
			label: 'Volume',
			valueText: `${Math.round(s.volume * 100)}%`,
			value: Math.round(s.volume * 100),
			min: 0,
			max: 200,
			step: 5,
			onChange: (v: number) => tweak('volume', v / 100),
		}),
		h(
			D.TableRowGroup,
			null,
			h(D.TableSwitchRow, {
				label: 'Add robot',
				subLabel: s.baseRobot ? 'Robot voice already has it' : 'Robot effect on top of any voice',
				value: s.robot || s.baseRobot,
				disabled: s.baseRobot,
				onValueChange: (on: boolean) => tweak('robot', on),
			}),
		),
	)
}

const fmt = (ms: number) => `${Math.floor(ms / 60000)}:${String(Math.floor(ms / 1000) % 60).padStart(2, '0')}`

function MusicSheet() {
	const [s, refresh] = useVc()
	if (!s) return Sheet('Play into call', undefined)
	const m = s.music
	const active = m.state !== 'Idle'
	const music = (...args: any[]) => {
		const err = call('music', args)
		if (err) toast(err)
		refresh()
	}
	return Sheet(
		'Play into call',
		'Everyone in the call hears it, mixed with your voice',
		h(
			D.TableRowGroup,
			{ title: 'Now playing' },
			h(D.TableRow, {
				label: m.error ? 'Couldn’t play' : active ? m.title : 'Nothing playing',
				subLabel: m.error
					? m.error
					: active
						? `${m.state === 'Paused' ? 'Paused' : 'Playing'}${m.durationMs ? ` · ${fmt(m.positionMs)} / ${fmt(m.durationMs)}` : ''}`
						: 'Pick an audio file from your phone',
			}),
		),
		h(
			D.Stack,
			{ direction: 'horizontal', spacing: 8 },
			h(D.Button, { text: 'Pick a song', variant: 'primary', grow: true, onPress: () => music('pick') }),
			h(D.Button, {
				text: m.state === 'Paused' ? 'Resume' : 'Pause',
				variant: 'secondary',
				disabled: !active,
				onPress: () => music('pause'),
			}),
			h(D.Button, { text: 'Stop', variant: 'secondary', disabled: !active, onPress: () => music('stop') }),
		),
		h(SliderCard, {
			label: 'Music volume',
			valueText: `${Math.round(m.volume * 100)}%`,
			value: Math.round(m.volume * 100),
			min: 0,
			max: 100,
			step: 1,
			onChange: (v: number) => music('volume', v / 100),
		}),
	)
}

function SavePresetAlert() {
	const [name, setName] = React.useState('')
	const save = () => {
		const res: string = call('presets', ['save', name])
		if (res.startsWith('error:')) toast(res.slice(6))
		else toast(`Saved “${res}”`)
		AlertActionCreators.dismissAlert('voice-changer-save')
	}
	return h(D.AlertModal, {
		title: 'Save this voice',
		extraContent: h(D.TextInput, { placeholder: 'Name', maxLength: 16, value: name, onChange: setName, autoFocus: true }),
		actions: h(
			D.Stack,
			{ spacing: 8 },
			h(D.AlertActionButton, { text: 'Save', variant: 'primary', onPress: save }),
			h(D.AlertActionButton, { text: 'Cancel', variant: 'secondary', onPress: () => AlertActionCreators.dismissAlert('voice-changer-save') }),
		),
	})
}

function PresetsSheet() {
	const [s, refresh] = useVc()
	if (!s) return Sheet('My presets', undefined)
	const preset = (...args: any[]) => call('presets', args)
	return Sheet(
		'My presets',
		'Tap to use · hold to share or delete',
		s.presets.length
			? h(
					D.TableRowGroup,
					{ title: 'Saved voices' },
					...s.presets.map((p, i) =>
						h(
							D.ContextMenu,
							{
								key: `p${i}-${p.name}`,
								title: p.name,
								triggerOnLongPress: true,
								items: [
									{
										label: 'Share code',
										action: () => {
											const code: string = preset('share', i)
											if (code) {
												Clipboard.setString(code)
												toast(`Code copied. Paste it in chat so friends can import “${p.name}”.`)
											}
										},
									},
									{
										label: 'Delete',
										variant: 'destructive',
										action: () => {
											preset('delete', i)
											refresh()
										},
									},
								],
							},
							(triggerProps: any) =>
								h(D.TableRow, {
									...triggerProps,
									label: p.name,
									subLabel: p.active ? 'In use' : undefined,
									onPress: () => {
										preset('apply', i)
										refresh()
									},
								}),
						),
					),
				)
			: h(D.Text, { variant: 'text-sm/medium', color: 'text-muted' }, 'No saved voices yet.'),
		h(
			D.TableRowGroup,
			null,
			h(D.TableRow, {
				label: 'Save current voice',
				subLabel: s.extras ? `${s.title} · ${s.extras}` : s.title,
				onPress: () => AlertActionCreators.openAlert('voice-changer-save', h(SavePresetAlert), refresh),
			}),
			h(D.TableRow, {
				label: 'Import from clipboard',
				subLabel: 'Paste a friend’s VC1. code',
				onPress: async () => {
					const text = await Clipboard.getString().catch(() => '')
					const res: string = preset('import', text ?? '')
					toast(res.startsWith('error:') ? res.slice(6) : `Imported “${res}”`)
					refresh()
				},
			}),
		),
	)
}

// ------------------------------------------------------------------ iOS (test build)
// On iPhone the voice engine is a separate tweak injected with Valenced. For now it only reports how
// Discord reads the mic, plus an optional robot test, so we know the real hook will work.

const isIOS = ReactNative.Platform?.OS === 'ios'

function iosStatus(): string {
	try {
		const r: any = callNativeMethodSync('jaxman.voicechanger.iosStatus' as any, [] as any)
		return typeof r === 'string' ? r : JSON.stringify(r)
	} catch {
		return ''
	}
}

function IosSheet() {
	const [status, setStatus] = React.useState(iosStatus)
	const [robot, setRobot] = React.useState(false)
	const [mommy, setMommy] = React.useState(false)
	React.useEffect(() => {
		const t = setInterval(() => setStatus(iosStatus()), 1000)
		return () => clearInterval(t)
	}, [])
	if (!status) {
		return Sheet(
			'Voice changer (iOS test)',
			'Voice engine tweak not found',
			h(D.Text, { variant: 'text-md/normal' }, 'Inject voicechanger-latest.deb together with Valenced when you sideload Discord, then reopen Discord.'),
		)
	}
	return Sheet(
		'Voice changer (iOS test)',
		'Join a call and talk for a few seconds',
		h(D.Card, null, h(D.Text, { variant: 'text-sm/medium' }, status)),
		h(
			D.TableRowGroup,
			null,
			h(D.TableSwitchRow, {
				label: 'Robot test',
				subLabel: 'Ask someone in the call if you sound like a robot',
				value: robot,
				onValueChange: (on: boolean) => {
					try {
						callNativeMethodSync('jaxman.voicechanger.iosRobot' as any, [on] as any)
					} catch {}
					setRobot(on)
					setStatus(iosStatus())
				},
			}),
			h(D.TableSwitchRow, {
				label: 'Mommy voice test',
				subLabel: 'The real Mommy voice from the Android version',
				value: mommy,
				onValueChange: (on: boolean) => {
					// pitch, distortion, volume, robot, flavor, formant, breath (same as Android presets)
					const args = on ? [0, 0, 1, false, 12, 1.17, 0.12] : [0, 0, 1, false, 0, 0, 0]
					try {
						callNativeMethodSync('jaxman.voicechanger.iosSetVoice' as any, args as any)
					} catch {}
					setMommy(on)
					setStatus(iosStatus())
				},
			}),
		),
		h(D.Button, {
			text: 'Copy report',
			variant: 'secondary',
			onPress: () => {
				Clipboard.setString(iosStatus())
				toast('Report copied')
			},
		}),
	)
}

// ------------------------------------------------------------------ call bar button

const HOOK_PATH = 'modules/voice_panel/native/controls/useControlsButtons.tsx'
const SOUNDBOARD_PATH = 'modules/voice_panel/native/controls/buttons/VoicePanelSoundboardButton.tsx'
const OUR_KEY = 'connected-voicechanger'

const cleanups: Array<() => unknown> = []
let soundboardExports: any

const openMain = () => open(isIOS ? IosSheet : MainSheet, 'voice-changer')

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
	return out
}

/** Person speaking: head and shoulders with three lines from the mouth, at Discord's 24px icon size. */
function SpeakerIcon({ color }: { color: string }) {
	const box = (style: object) =>
		h(ReactNative.View, { style: { position: 'absolute', backgroundColor: color, ...style } })
	const line = (top: number, deg: number) =>
		box({ left: 15.5, top, width: 6.5, height: 2.2, borderRadius: 1.1, transform: [{ rotate: `${deg}deg` }] })
	return h(
		ReactNative.View,
		{ style: { width: 24, height: 24 } },
		box({ left: 3, top: 2.5, width: 10, height: 10, borderRadius: 5 }),
		box({ left: 0.5, top: 14, width: 15, height: 9, borderTopLeftRadius: 7.5, borderTopRightRadius: 7.5, borderBottomLeftRadius: 2, borderBottomRightRadius: 2 }),
		line(3.5, -35),
		line(7.4, 0),
		line(11.3, 35),
	)
}

/** Turns a rendered Soundboard button into the voice button: our icon, label and action. */
function restyle(result: any) {
	if (!React.isValidElement(result)) return result
	const kids = React.Children.toArray((result.props as any).children)
	const newKids = kids.map((kid: any, i) => {
		if (i !== kids.length - 1 || !React.isValidElement(kid)) return kid
		const iconEl: any = React.Children.toArray((kid.props as any).children)[0]
		const color = iconEl?.props?.color ?? '#dcdcdf' // same color as the other call bar icons
		return React.cloneElement(kid as any, {}, h(SpeakerIcon, { color }))
	})
	return React.cloneElement(
		result as any,
		{ onPress: openMain, accessibilityLabel: 'Voice changer', accessibilityHint: 'Opens voices and effects' },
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
		try {
			ActionSheetActionCreators.hideActionSheet('voice-changer')
		} catch {}
	},
})

declare module '@valenced/modules/native' {
	export interface NativeMethods {
		'jaxman.voicechanger.status': [args: [], returnValue: Record<string, unknown>]
		'jaxman.voicechanger.isActive': [args: [], returnValue: boolean]
		'jaxman.voicechanger.state': [args: [], returnValue: string]
		'jaxman.voicechanger.setPreset': [args: [index: number], returnValue: string]
		'jaxman.voicechanger.setTweak': [args: [what: string, value: number | boolean], returnValue: string]
		'jaxman.voicechanger.reset': [args: [], returnValue: string]
		'jaxman.voicechanger.setMonitor': [args: [on: boolean], returnValue: string]
		'jaxman.voicechanger.music': [args: any[], returnValue: string]
		'jaxman.voicechanger.presets': [args: any[], returnValue: string]
	}
}
