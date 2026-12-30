/*
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */

package org.dslul.openboard.inputmethod.latin;

import android.Manifest;
import android.os.Handler;
import android.os.Looper;
import android.widget.Toast;

import org.dslul.openboard.inputmethod.latin.common.Constants;
import org.dslul.openboard.inputmethod.latin.permissions.PermissionsManager;
import org.dslul.openboard.inputmethod.latin.permissions.PermissionsUtil;

import dev.tinyvoice.asr.Dictation;

/**
 * Voice input recognized on the device. Final text goes to the editor; the text that can still change is shown in the
 * suggestion strip.
 */
final class VoiceInput implements Dictation.Listener {
    /** The microphone is not left on when nobody speaks. */
    private static final long SILENCE_TIMEOUT_MILLIS = 30000;

    private final LatinIME mLatinIME;
    private final Handler mHandler = new Handler(Looper.getMainLooper());
    private final Runnable mFinish = this::finish;

    private Dictation mDictation;
    private boolean mFinishing;
    private boolean mHasInsertedText;
    private String mPartial = "";

    VoiceInput(final LatinIME latinIME) {
        mLatinIME = latinIME;
    }

    /** Starts listening, or stops and waits for the last words. */
    void toggle() {
        if (mDictation != null) {
            finish();
            return;
        }
        if (!PermissionsUtil.checkAllPermissionsGranted(mLatinIME, Manifest.permission.RECORD_AUDIO)) {
            PermissionsManager.get(mLatinIME).requestPermissions(allGranted -> {
                if (!allGranted) {
                    showError(R.string.voice_input_permission_needed);
                }
            }, null /* activity */, Manifest.permission.RECORD_AUDIO);
            return;
        }
        mFinishing = false;
        mHasInsertedText = false;
        mPartial = "";
        mDictation = new Dictation(mLatinIME, RichInputMethodManager.getInstance().getVoiceInputLanguage(), this);
        showStatus();
        mHandler.postDelayed(mFinish, SILENCE_TIMEOUT_MILLIS);
    }

    /** Stops at once, keeping the words recognized so far. */
    void stop() {
        if (mDictation == null) {
            return;
        }
        mDictation.cancel();
        final String partial = mPartial;
        end();
        insert(partial);
    }

    /**
     * Web pages move to another field, maybe a password, without finishing the input, and two fields of the same type
     * look the same from here. What was said for the previous field must not go there.
     */
    void onStartInputView() {
        if (mDictation != null) {
            mDictation.cancel();
            end();
        }
    }

    private void finish() {
        mFinishing = true;
        mHandler.removeCallbacks(mFinish);
        mDictation.stop();
        showStatus();
    }

    private void end() {
        mHandler.removeCallbacks(mFinish);
        mDictation = null;
        mPartial = "";
        mLatinIME.showVoiceInputStatus(null);
    }

    @Override
    public void onText(final String text, final String partial) {
        mPartial = partial;
        insert(text);
        showStatus();
        if (!mFinishing) {
            mHandler.removeCallbacks(mFinish);
            mHandler.postDelayed(mFinish, SILENCE_TIMEOUT_MILLIS);
        }
    }

    @Override
    public void onEnd(final Exception error) {
        final String partial = mPartial;
        end();
        insert(partial);
        if (error != null) {
            showError(R.string.voice_input_failed);
        }
    }

    private void insert(final String text) {
        if (text.isEmpty()) {
            return;
        }
        String toInsert = text;
        if (!mHasInsertedText) {
            mHasInsertedText = true;
            // Commits the word being typed, and the space due after a picked suggestion.
            mLatinIME.insertText("");
            final int before = mLatinIME.mInputLogic.mConnection.getCodePointBeforeCursor();
            if (before != Constants.NOT_A_CODE && !Character.isWhitespace(before)) {
                toInsert = " " + text;
            }
        }
        // Backspace deletes the whole last inserted text: make that the last character only.
        final int last = toInsert.offsetByCodePoints(toInsert.length(), -1);
        if (last > 0) {
            mLatinIME.insertText(toInsert.substring(0, last));
        }
        mLatinIME.insertText(toInsert.substring(last));
    }

    private void showStatus() {
        final String partial = mPartial.trim();
        mLatinIME.showVoiceInputStatus(!partial.isEmpty() ? partial : mLatinIME.getText(
                mFinishing ? R.string.voice_input_finishing : R.string.voice_input_listening));
    }

    private void showError(final int message) {
        Toast.makeText(mLatinIME, message, Toast.LENGTH_LONG).show();
    }
}
