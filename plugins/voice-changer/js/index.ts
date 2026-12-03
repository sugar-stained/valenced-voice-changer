/**
 * Voice Changer, JS side.
 * The test build does all its work natively; this only logs the hook status.
 */

import { callNativeMethod } from '@valenced/modules/native'

export default plugin({
	start() {
		console.log('[VoiceChanger] JS started')
		callNativeMethod('jaxman.voicechanger.status', []).then((s) =>
			console.log(`[VoiceChanger] status: ${JSON.stringify(s)}`),
		)
	},
	stop() {
		console.log('[VoiceChanger] JS stopped')
	},
})

declare module '@valenced/modules/native' {
	export interface NativeMethods {
		'jaxman.voicechanger.status': [args: [], returnValue: Record<string, unknown>]
	}
}
