/**
 * Custom Home Icon: replaces the Discord logo on the home button (top of the server list, opens your
 * DMs) with any image you choose. JavaScript only, so it works on Android and iOS.
 *
 * The home button is Discord's `GuildsBarMessages` component. We patch its render output, find the
 * logo icon inside it, and swap that for an image that fills the button.
 */

import { Design } from '@valenced/discord/design'
import { getModuleWithImportedPath } from '@valenced/discord/utils/modules/finders'
import { getJsonStorage, pluginStoragePathFor } from '@valenced/json-storage'
import { after } from '@valenced/patcher'
import { React, ReactNative } from '@valenced/react'

const ID = 'jaxman.customhomeicon'
const HOME_BUTTON_PATH = 'modules/guilds_bar/native/GuildsBarMessages.tsx'
const h = React.createElement as any
const D: any = Design

type Settings = { url: string; shape: 'circle' | 'rounded' }
const storage = getJsonStorage<Settings>(pluginStoragePathFor(ID, 'settings.json'), {
	default: { url: '', shape: 'circle' },
})

/** What happened on the last render, shown on the settings page. */
let lastResult = 'The home button hasn’t been drawn yet. Open the server list.'
const cleanups: Array<() => unknown> = []

function typeName(t: any): string {
	if (!t) return ''
	if (typeof t === 'string') return t
	return t.displayName || t.name || t.type?.displayName || t.type?.name || t.render?.name || ''
}

function describe(el: any, depth = 4): string {
	if (!React.isValidElement(el)) return Array.isArray(el) ? `[${el.length}]` : typeof el
	const kids = React.Children.toArray((el.props as any)?.children)
	const inner = depth > 0 && kids.length ? `(${kids.map(k => describe(k, depth - 1)).join(', ')})` : ''
	return `<${typeName((el as any).type) || '?'}>${inner}`
}

/** The Discord logo: a Clyde/Discord-named icon, or else the first icon component. */
function isLogo(el: any): boolean {
	const n = typeName(el?.type)
	return /clyde|discord|logo/i.test(n) && /icon|logo/i.test(n)
}
function isAnyIcon(el: any): boolean {
	return /Icon$/.test(typeName(el?.type))
}

function imageFor(s: Settings) {
	return h(ReactNative.Image, {
		source: { uri: s.url },
		resizeMode: 'cover',
		style: {
			position: 'absolute',
			top: 0,
			left: 0,
			right: 0,
			bottom: 0,
			borderRadius: s.shape === 'circle' ? 999 : 14,
		},
	})
}

/** Walks the rendered tree and swaps the first element that matches `test`. */
function swap(el: any, test: (e: any) => boolean, replacement: any): [any, boolean] {
	if (!React.isValidElement(el)) return [el, false]
	if (test(el)) return [replacement, true]
	const children = (el.props as any)?.children
	if (children === undefined) return [el, false]
	let done = false
	const mapped = React.Children.map(children, (c: any) => {
		if (done) return c
		const [n, ok] = swap(c, test, replacement)
		if (ok) done = true
		return n
	})
	if (!done) return [el, false]
	return [React.cloneElement(el as any, {}, ...(Array.isArray(mapped) ? mapped : [mapped])), true]
}

function patchHomeButton(result: any) {
	const s = storage.cache as Settings | undefined
	if (!s?.url) {
		lastResult = 'No image set yet.'
		return result
	}
	const img = imageFor(s)
	let [out, ok] = swap(result, isLogo, img)
	if (!ok) [out, ok] = swap(result, isAnyIcon, img)
	lastResult = ok
		? 'Home icon replaced ✓'
		: `Couldn’t find the logo inside the home button. Copy this and send it to the developer:\n${describe(result)}`
	return ok ? out : result
}

function Settings() {
	const saved = storage.use() as Settings | undefined
	const [url, setUrl] = React.useState(saved?.url ?? '')
	const [, tick] = React.useState(0)
	React.useEffect(() => {
		const t = setInterval(() => tick(x => x + 1), 1000)
		return () => clearInterval(t)
	}, [])
	const shape = saved?.shape ?? 'circle'
	const looksLikeImage = /^https?:\/\/\S+/i.test(url.trim())
	return h(
		ReactNative.ScrollView,
		{ contentContainerStyle: { padding: 16, paddingBottom: 48 } },
		h(
			D.Stack,
			{ spacing: 16 },
			h(D.TextInput, {
				label: 'Image link',
				placeholder: 'https://…/your-image.gif',
				value: url,
				onChange: setUrl,
				autoCapitalize: 'none',
				autoCorrect: false,
				description: 'Paste a direct link to a PNG, JPG or GIF. Animated GIFs work. Tip: in Discord, open an image, tap Copy Link.',
			}),
			looksLikeImage
				? h(
						D.Card,
						null,
						h(
							ReactNative.View,
							{ style: { alignItems: 'center' } },
							h(D.Text, { variant: 'text-sm/medium', color: 'text-muted', style: { marginBottom: 8 } }, 'Preview'),
							h(
								ReactNative.View,
								{ style: { width: 56, height: 56 } },
								imageFor({ url: url.trim(), shape }),
							),
						),
					)
				: null,
			h(
				D.TableRadioGroup,
				{
					title: 'Shape',
					value: shape,
					onChange: (v: Settings['shape']) => storage.set({ shape: v }),
				},
				h(D.TableRadioRow, { label: 'Circle', value: 'circle' }),
				h(D.TableRadioRow, { label: 'Rounded square', value: 'rounded' }),
			),
			h(D.Button, {
				text: 'Save',
				variant: 'primary',
				disabled: !looksLikeImage,
				onPress: () => storage.set({ url: url.trim() }),
			}),
			h(D.Button, {
				text: 'Use the normal Discord logo',
				variant: 'secondary',
				onPress: () => {
					setUrl('')
					storage.set({ url: '' })
				},
			}),
			h(D.Text, { variant: 'text-sm/normal', color: 'text-muted' }, `Status: ${lastResult}`),
		),
	)
}

export default plugin({
	SettingsComponent: Settings,
	start() {
		storage.get().catch(() => {})
		cleanups.push(
			getModuleWithImportedPath(HOME_BUTTON_PATH, (exports: any) => {
				const exp = exports?.default
				if (typeof exp === 'function') cleanups.push(after(exports, 'default', patchHomeButton))
				else if (exp && typeof exp.type === 'function') cleanups.push(after(exp, 'type', patchHomeButton))
				else lastResult = `Home button module looks different than expected: ${Object.keys(exports ?? {}).join(', ')}`
			}) as unknown as () => unknown,
		)
	},
	stop() {
		for (const c of cleanups.splice(0)) {
			try {
				c()
			} catch {}
		}
	},
})
