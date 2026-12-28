package com.watchreader.engine.source

import org.jsoup.Jsoup
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * Comprehensive tests for the sandboxed Mozilla Rhino Legado `@js:` / `<js>` engine:
 * - Standard Legado searchUrl / bookList / field script transformations
 * - ES6 template strings, JSON, RegExp, safe `java.*` / `source.*` / `cookie.*` bindings
 * - `&&` rule concatenation and `text.xxx@href` selector support
 * - Strict zero-reflection sandbox blocking `java.lang.Runtime` / `java.io.File` / `Packages`
 * - Uncatchable infinite-loop timeout guard preventing smartwatch freezes
 */
class LegadoJsEngineTest {

    @Test
    fun evalAtJsSearchUrlWithEs6TemplateAndPostOptions() {
        val provider = LegadoSourceProvider()
        val cookieJar = LegadoCookieJsBinding()
        val spec = """
            @js:
            var url = source.getKey() + "/api/search";
            var token = java.md5Encode(key + ":" + page);
            var opts = {
              "method": "POST",
              "body": `q=${'$'}{java.encodeURI(key)}&p=${'$'}{page}&sig=${'$'}{token}`
            };
            url + "," + JSON.stringify(opts);
        """.trimIndent()

        val resolved = provider.resolveSearchUrlSpec(
            baseUrl = "https://books.example.org",
            sourceName = "Demo Source",
            searchUrlSpec = spec,
            keyword = "三体",
            page = 2,
            sourceHeaders = emptyMap(),
            cookieJar = cookieJar
        )

        val (urlPart, optObj) = LegadoRuleEvaluator.splitUrlAndOptions(resolved)
        assertEquals("https://books.example.org/api/search", urlPart)
        assertEquals("POST", optObj?.get("method")?.asString)
        val body = optObj?.get("body")?.asString.orEmpty()
        assertTrue(body.contains("p=2"))
        assertTrue(body.contains("sig="))
    }

    @Test
    fun splitAndRunChainedPreJsSelectorAndPostJs() {
        val rule = """
            <js>result.replace(/<!--ad-->/g, "")</js>
            $.data.items[*]@js:
            var arr = JSON.parse(result);
            if (arr.length === 0) { java.longToast("empty"); }
            JSON.stringify(arr.filter(function(x){ return x.open === true; }));
        """.trimIndent()

        val split = LegadoRuleEvaluator.splitRuleAndJs(rule)
        assertEquals(1, split.preScripts.size)
        assertEquals("$.data.items[*]", split.coreRule)
        assertEquals(1, split.postScripts.size)

        val rawResponse = """<!--ad-->{"data":{"items":[{"name":"OpenBook","open":true},{"name":"Closed","open":false}]}}"""
        val ctx = LegadoJsContext(result = rawResponse, baseUrl = "https://example.org")
        val jar = LegadoCookieJsBinding()

        val cleaned = LegadoRuleEvaluator.applyPreJs(rawResponse, split, ctx, jar)
        val jsonRoot = LegadoRuleEvaluator.tryParseJson(cleaned)!!
        val selected = LegadoRuleEvaluator.selectJsonList(jsonRoot, split.coreRule)
        assertEquals(2, selected.size)

        val postOut = LegadoRuleEvaluator.applyPostJs(
            com.google.gson.Gson().toJson(selected),
            split,
            ctx,
            jar
        )
        val finalList = LegadoRuleEvaluator.tryParseJson(postOut)!!.asJsonArray
        assertEquals(1, finalList.size())
        assertEquals("OpenBook", finalList[0].asJsonObject.get("name").asString)
    }

    @Test
    fun supportsConcatRulesTextSelectorAndInlineMustacheJs() {
        val json = LegadoRuleEvaluator.tryParseJson("""{"status":"完结","cat":"科幻","up":"2026"}""")!!
        val joined = LegadoRuleEvaluator.evalJsonString(json, "$.status&&$.cat&&$.up")
        assertEquals("完结 · 科幻 · 2026", joined)

        val doc = Jsoup.parse(
            """<div><a href="/toc/99.html">完整目录页</a></div>""",
            "https://example.org"
        )
        assertEquals("/toc/99.html", LegadoRuleEvaluator.evalHtmlString(doc, "text.完整目录页@href"))

        val mustache = LegadoJsEngine.evalInlineMustache(
            template = "https://example.org/p/{{page + 1}}?q={{java.base64Encode(key)}}",
            jsContext = LegadoJsContext(key = "hello", page = 2)
        )
        assertEquals("https://example.org/p/3?q=aGVsbG8=", mustache)
    }

    @Test
    fun safeBridgeEncodersAndPerHostCookieJarWork() {
        val jar = LegadoCookieJsBinding()
        val out = LegadoJsEngine.eval(
            script = """
                cookie.setCookie("https://demo.example.org/a", "sid=abc123; theme=dark");
                var dec = java.base64Decode(java.base64Encode("腕阅WatchReader"));
                dec + "|" + cookie.getCookie("https://demo.example.org/b");
            """.trimIndent(),
            jsContext = LegadoJsContext(baseUrl = "https://demo.example.org"),
            cookieJar = jar
        )
        assertTrue(out.startsWith("腕阅WatchReader|"))
        assertTrue(out.contains("sid=abc123"))
        assertTrue(out.contains("theme=dark"))
    }

    @Test
    fun sandboxBlocksArbitraryJavaReflectionAndFileSystemAccess() {
        val payloads = listOf(
            "Packages.java.lang.Runtime.getRuntime()",
            "new java.io.File('/etc/passwd')",
            "java.getClass().forName('java.lang.Runtime')"
        )
        for (payload in payloads) {
            val res = runCatching {
                LegadoJsEngine.eval(payload, LegadoJsContext(baseUrl = "https://example.org"))
            }
            assertTrue("Expected sandbox to reject: $payload", res.isFailure)
        }
    }

    @Test
    fun infiniteLoopCannotEvadeTimeoutGuardEvenInsideTryCatch() {
        val start = System.currentTimeMillis()
        try {
            LegadoJsEngine.eval(
                script = "try { while (true) {} } catch (e) { while (true) {} }",
                jsContext = LegadoJsContext(),
                timeoutMs = 150L
            )
            fail("Expected LegadoJsTimeoutError to abort infinite loop")
        } catch (err: LegadoJsTimeoutError) {
            val elapsed = System.currentTimeMillis() - start
            assertTrue("Timeout took too long: ${elapsed}ms", elapsed < 2000L)
            assertFalse(err.message.isNullOrBlank())
        }
    }
}
