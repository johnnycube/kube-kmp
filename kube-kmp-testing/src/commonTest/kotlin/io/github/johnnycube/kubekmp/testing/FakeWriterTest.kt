package io.github.johnnycube.kubekmp.testing

import io.github.johnnycube.kubekmp.client.DeleteOptions
import io.github.johnnycube.kubekmp.client.KubeClient
import io.github.johnnycube.kubekmp.client.KubeRequests
import io.github.johnnycube.kubekmp.client.ListOptions
import io.github.johnnycube.kubekmp.client.Patch
import io.github.johnnycube.kubekmp.client.ReviewResource
import io.github.johnnycube.kubekmp.client.writer
import io.github.johnnycube.kubekmp.core.GroupVersionResource
import io.github.johnnycube.kubekmp.core.KubeClientClosedException
import io.github.johnnycube.kubekmp.core.KubeException
import io.github.johnnycube.kubekmp.core.KubeObject
import io.github.johnnycube.kubekmp.core.KubeStatus
import io.github.johnnycube.kubekmp.core.NotSentReason
import io.github.johnnycube.kubekmp.core.ResourceRef
import io.github.johnnycube.kubekmp.stream.ExecOptions
import io.github.johnnycube.kubekmp.stream.PortForwardOptions
import io.github.johnnycube.kubekmp.writes.OutgoingWrite
import io.github.johnnycube.kubekmp.writes.SendCheck
import io.github.johnnycube.kubekmp.writes.WriteKind
import kotlinx.coroutines.test.runTest
import kotlin.coroutines.cancellation.CancellationException
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

private val podsGvr = GroupVersionResource("", "v1", "pods")
private val pods = ResourceRef(podsGvr, namespaced = true)

private fun pod(name: String): KubeObject =
    KubeObject.parse("""{"apiVersion":"v1","kind":"Pod","metadata":{"name":"$name","namespace":"shop"}}""")

/** The writer of [FakeKubeClient] and its check: asked once per write, before anything is recorded or changed. */
class FakeWriterTest {
    @Test
    fun aRefusalRecordsAndChangesNothing() = runTest {
        val fake = FakeKubeClient()
        fake.put(podsGvr, pod("a"))
        val version = fake.resourceVersion
        val writer = fake.writer { false }
        val writes = listOf<suspend () -> Unit>(
            { writer.create(pods.inNamespace("shop"), pod("b")) },
            { writer.update(pods.obj("a", "shop"), pod("a")) },
            { writer.patch(pods.obj("a", "shop"), Patch.Merge("{}")) },
            { writer.delete(pods.obj("a", "shop")) },
            { writer.deleteCollection(pods.inNamespace("shop"), ListOptions(), everything = true) },
            { writer.exec(pods.obj("a", "shop"), ExecOptions(listOf("ls"))) { } },
            { writer.portForward(pods.obj("a", "shop"), PortForwardOptions(80)) { } },
        )
        for (write in writes) {
            val error = assertFailsWith<KubeException.NotSent> { write() }
            assertEquals(NotSentReason.REFUSED to 1, error.reason to error.attempt)
        }
        assertTrue(fake.calls.isEmpty())
        assertEquals(version, fake.resourceVersion)
        assertEquals(listOf("a"), fake.objects(podsGvr).map { it.name })
        assertTrue(fake.openedExecs.isEmpty() && fake.openedPortForwards.isEmpty())
    }

    @Test
    fun theCheckSeesWhatTheRealClientWouldSend() = runTest {
        val fake = FakeKubeClient()
        fake.server = "https://kube.example:6443"
        val seen = ArrayList<OutgoingWrite>()
        val writer = fake.writer {
            seen += it
            true
        }
        writer.create(pods.inNamespace("shop"), pod("a"))
        writer.patch(pods.obj("a", "shop").subresource("status"), Patch.Merge("""{"status":{}}"""))
        writer.deleteCollection(pods.inNamespace("shop"), ListOptions(labelSelector = "x=y"))
        val (create, patch, collection) = seen
        assertEquals(listOf(WriteKind.CREATE, WriteKind.PATCH, WriteKind.DELETE_COLLECTION), seen.map { it.kind })
        assertTrue(seen.all { it.server == "https://kube.example:6443" && it.tlsServerName == null && it.attempt == 1 })
        assertEquals(listOf("POST", "PATCH", "DELETE"), seen.map { it.method })
        assertEquals(listOf(null, "a", null), seen.map { it.name })
        assertEquals("status", patch.subresource)
        assertContentEquals(fake.calls[0].body?.encodeToByteArray(), create.body())
        assertEquals("application/merge-patch+json", patch.contentType)
        val request = KubeRequests.deleteCollection(pods.inNamespace("shop"), ListOptions(labelSelector = "x=y"), DeleteOptions())
        assertEquals(request.query, collection.query)
    }

    @Test
    fun aScriptedFailureComesAfterTheCheck() = runTest {
        val fake = FakeKubeClient()
        fake.failNext(Verb.CREATE, KubeException.Api(KubeStatus(code = 403, status = "Failure", reason = "Forbidden")))
        assertFailsWith<KubeException.NotSent> { fake.writer { false }.create(pods.inNamespace("shop"), pod("a")) }
        val forbidden = assertFailsWith<KubeException.Api> { fake.writer().create(pods.inNamespace("shop"), pod("a")) }
        assertEquals(403, forbidden.status.code)
        assertEquals(1, fake.calls.size)
    }

    @Test
    fun aThrowingCheckFailsAndACancellationOrAnErrorStaysWhatItIs() = runTest {
        val fake = FakeKubeClient()
        val thrown = IllegalStateException("gone")
        val failed = assertFailsWith<KubeException.NotSent> { fake.writer { throw thrown }.delete(pods.obj("a", "shop")) }
        assertEquals(NotSentReason.CHECK_FAILED, failed.reason)
        assertSame(thrown, failed.cause)
        assertFailsWith<CancellationException> { fake.writer { throw CancellationException("stop") }.delete(pods.obj("a", "shop")) }
        val assertion = AssertionError("not a refusal")
        assertSame(assertion, assertFailsWith<AssertionError> { fake.writer { throw assertion }.delete(pods.obj("a", "shop")) })
        assertTrue(fake.calls.isEmpty())
    }

    @Test
    fun aClosedFakeFailsBeforeTheCheck() = runTest {
        val fake = FakeKubeClient()
        var asked = 0
        val writer = fake.writer(
            SendCheck {
                asked++
                true
            },
        )
        fake.close()
        assertFalse(assertFailsWith<KubeClientClosedException> { writer.create(pods.inNamespace("shop"), pod("a")) }.maybeSent)
        val exec = assertFailsWith<KubeClientClosedException> { writer.exec(pods.obj("a", "shop"), ExecOptions(listOf("ls"))) { } }
        assertFalse(exec.maybeSent)
        assertEquals(0, asked)
    }

    @Test
    fun aReviewAnswersWhatIsScriptedElse404() = runTest {
        val fake: KubeClient = FakeKubeClient().apply {
            setReview(ReviewResource.SELF_SUBJECT_REVIEWS) { body ->
                KubeObject.parse(body.raw.toString().dropLast(1) + ""","status":{"userInfo":{"username":"ada"}}}""")
            }
        }
        val review = KubeObject.parse("""{"apiVersion":"authentication.k8s.io/v1","kind":"SelfSubjectReview"}""")
        val answer = fake.review(ReviewResource.SELF_SUBJECT_REVIEWS, review)
        assertTrue("ada" in answer.raw.toString())
        val missing = assertFailsWith<KubeException.Api> { fake.review(ReviewResource.SELF_SUBJECT_ACCESS_REVIEWS, review) }
        assertTrue(missing.isNotFound)
        val calls = (fake as FakeKubeClient).calls
        assertEquals(listOf(Verb.REVIEW, Verb.REVIEW), calls.map { it.verb })
        assertEquals("/apis/authentication.k8s.io/v1/selfsubjectreviews", calls[0].path)
        assertEquals(review.raw.toString(), calls[0].body)
        assertNull(calls[0].options)
    }
}
