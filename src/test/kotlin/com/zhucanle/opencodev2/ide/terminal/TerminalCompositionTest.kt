package com.zhucanle.opencodev2.ide.terminal

import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.editor.EditorCustomElementRenderer
import com.intellij.openapi.util.Disposer
import com.intellij.testFramework.PlatformTestUtil
import com.intellij.testFramework.fixtures.BasePlatformTestCase

import javax.swing.JPanel

class TerminalCompositionTest : BasePlatformTestCase() {
    private fun preedit(offset: Int = 0) = checkNotNull(
        myFixture.editor.inlayModel.addInlineElement(
            offset,
            Class.forName("com.intellij.openapi.editor.impl.InputMethodInlayRenderer")
                .getConstructor(String::class.java).newInstance("pin yin") as EditorCustomElementRenderer
        )
    )

    fun testTerminalOutputRemovingPreeditDefersWrapRefreshUntilAfterDocumentUpdate() {
        myFixture.configureByText("output.txt", "full row\nnext")
        val editor = myFixture.editor
        editor.settings.isUseSoftWraps = true
        TerminalComposition.install(editor, editor.component, testRootDisposable)
        val inlay = preedit(3)
        WriteCommandAction.runWriteCommandAction(project) {
            editor.document.replaceString(0, 8, "new output")
        }
        assertFalse(inlay.isValid)
        assertFalse("Must not refresh the caret inside a document change", editor.settings.isUseSoftWraps)
        PlatformTestUtil.dispatchAllInvocationEventsInIdeEventQueue()
        assertTrue(editor.settings.isUseSoftWraps)
    }

    fun testReplacingPreeditKeepsWrappingSuspendedAcrossQueuedRestores() {
        myFixture.configureByText("typing.txt", "full row\nnext")
        val editor = myFixture.editor
        editor.settings.isUseSoftWraps = true
        TerminalComposition.install(editor, editor.component, testRootDisposable)
        var current = preedit()
        repeat(3) {
            Disposer.dispose(current)
            assertFalse(editor.settings.isUseSoftWraps)
            current = preedit()
        }
        PlatformTestUtil.dispatchAllInvocationEventsInIdeEventQueue()
        assertFalse(editor.settings.isUseSoftWraps)
        Disposer.dispose(current)
        PlatformTestUtil.dispatchAllInvocationEventsInIdeEventQueue()
        assertTrue(editor.settings.isUseSoftWraps)
    }

    fun testRestoresOnCancellationAndDisposalDuringComposition() {
        myFixture.configureByText("grid.txt", "full row\nnext")
        val editor = myFixture.editor
        val owner = Disposer.newDisposable(testRootDisposable)
        editor.settings.isUseSoftWraps = true
        TerminalComposition.install(editor, editor.component, owner)
        val first = preedit()
        assertFalse(editor.settings.isUseSoftWraps)
        Disposer.dispose(first)
        PlatformTestUtil.dispatchAllInvocationEventsInIdeEventQueue()
        assertTrue(editor.settings.isUseSoftWraps)
        val second = preedit()
        assertFalse(editor.settings.isUseSoftWraps)
        Disposer.dispose(owner)
        assertTrue(editor.settings.isUseSoftWraps)
        Disposer.dispose(second)
        val afterDisposal = preedit()
        assertTrue(editor.settings.isUseSoftWraps)
        Disposer.dispose(afterDisposal)
        assertTrue(editor.settings.isUseSoftWraps)
    }

    fun testLeavesUnrelatedEditorsAndDisabledWrappingAlone() {
        myFixture.configureByText("outside.txt", "other")
        val editor = myFixture.editor
        editor.settings.isUseSoftWraps = true
        TerminalComposition.install(editor, JPanel(), testRootDisposable)
        val outside = preedit()
        assertTrue(editor.settings.isUseSoftWraps)
        Disposer.dispose(outside)
        editor.settings.isUseSoftWraps = false
        TerminalComposition.install(editor, editor.component, testRootDisposable)
        Disposer.dispose(preedit())
        assertFalse(editor.settings.isUseSoftWraps)
    }
}
