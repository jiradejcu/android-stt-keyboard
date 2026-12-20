package com.voicekb.ime

/**
 * "Mumhy Voice Typing": a separate, voice-only entry in the keyboard list, the way Google Voice
 * Typing is separate from Gboard. Keyboards with a voice button (e.g. Samsung Keyboard's mic) and
 * the system's voice-input shortcut look for this kind of entry. It opens straight into the big
 * voice panel; ⌨ goes back to the keyboard you came from.
 */
class VoiceTypingService : VoiceImeService() {
    override val voiceOnly = true
}
