package io.github.ccch1mneyyy.dsh_app.runtime

import io.github.ccch1mneyyy.dsh_app.phone.PhoneGuest
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.file.Files

/** Linux CI, no su/namespaces/network. The real packaging recipe, shim, boot module, bridge,
 * overlays and deployment programs run in temporary trees. Only the DSH CLI/pnpm payloads,
 * account lookup and (in the signal test) procfs/pidfds are fixtures. */
class DroidspacesDeploymentTest {
    @get:Rule val temp = TemporaryFolder()
    private val appId = "io.github.ccch1mneyyy.dsh_app.test"
    private val runA = "22000000-1000-4000-8000-000000000001"
    private val runB = "22000000-1000-4000-8000-000000000002"
    private val home by lazy { temp.newFolder("account") }
    private val source by lazy { temp.newFolder("payload") }
    private val base get() = File(home, ".dsh-go-$appId-ubuntu")
    private val repo by lazy { generateSequence(File(".").canonicalFile) { it.parentFile }.first { File(it, "runtime/lib/rtbuild.py").isFile } }
    private val nsNet get() = DroidspacesRuntime.hostNamespace("net")
    private val nsUid get() = DroidspacesRuntime.hostNamespace("user")
    private val fakePasswd get() = "import os,pwd,types\npwd.getpwnam=lambda name: types.SimpleNamespace(pw_uid=os.geteuid(),pw_dir=${JSONObject.quote(home.absolutePath)})\n"

    private fun checked(result: Pair<Int,String>): String {
        assertEquals(result.second, 0, result.first)
        return result.second.trim()
    }
    private fun guest(body: String, args: List<String> = emptyList(), tar: List<String>? = null,
                      bytes: ByteArray? = null, net: String = nsNet, userNs: String = nsUid) = DroidspacesCommand.run(
        listOf("python3", "-I", "-c", fakePasswd + DroidspacesGuest.scope + "\n" + body, appId, "ubuntu", "fixture", net, userNs) + args, 45, bytes, tar)
    private fun put(rel: String, text: String) = File(source, rel).apply { parentFile!!.mkdirs(); writeText(text) }
    private fun tar(entries: List<String>) = listOf("tar", "-cf", "-", "-C", source.path) + entries
    private fun deadline() = (System.currentTimeMillis() / 1000.0 + 40).toString()
    private fun install(version: String = "fixture", producer: List<String> = tar(DroidspacesRuntime.engineEntries), until: String = deadline()) = guest(
        DroidspacesGuest.archive + "\n" + DroidspacesGuest.engine, listOf(version, JSONArray(DroidspacesRuntime.engineEntries).toString(), until), producer)
    private fun overlays(id: String, entries: List<String>) = guest(DroidspacesGuest.archive + "\n" + DroidspacesGuest.overlay,
        listOf(id, JSONArray(entries).toString(), "false", Files.getAttribute(home.toPath(), "unix:uid").toString(), deadline()), if (entries.isEmpty()) null else tar(entries))

    private fun buildFixture(): List<String> {
        val recipe = """
            import sys, pathlib, json, shutil, shlex
            root, repo = map(pathlib.Path, sys.argv[1:3])
            sys.path.insert(0, str(repo/'runtime/lib'))
            import rtbuild
            for name, item in rtbuild.overlay_entries({'runtimeVersion':'fixture'}, with_bridge=True, with_pnpm=True).items():
                if name in ('usr/local/bin/dsh', 'opt/dsh-go/boot-cache.mjs', 'opt/node/etc/npmrc', 'etc/dsh-app/runtime.json', 'etc/dsh-app/dsh-web.patch.yml'):
                    f=root/name; f.parent.mkdir(parents=True,exist_ok=True); f.write_bytes(item.data); f.chmod(item.mode)
            bridge=repo/'runtime/bridge/dsh-go-bridge'
            for f in rtbuild.bridge_package_files(bridge):
                dest=root/'opt/dsh-go/dsh-go-bridge'/f.relative_to(bridge); dest.parent.mkdir(parents=True,exist_ok=True); shutil.copyfile(f,dest)
            node=root/'opt/node/bin/node'; node.parent.mkdir(parents=True,exist_ok=True)
            node.write_text('#!/bin/sh\nexport FIXTURE_NODE="${'$'}0"\nexec '+shlex.quote(shutil.which('node'))+' "${'$'}@"\n'); node.chmod(0o755)
            yaml=root/'opt/dsh/node_modules/js-yaml/index.js'; yaml.parent.mkdir(parents=True,exist_ok=True)
            shutil.copyfile('/usr/share/nodejs/js-yaml/dist/js-yaml.js',yaml)
            print(json.dumps(rtbuild.launch_template()['argv']))
        """.trimIndent()
        val argv = JSONArray(checked(DroidspacesCommand.run(listOf("python3", "-I", "-B", "-c", recipe, source.path, repo.path), 20)))
        put("opt/dsh/node_modules/@deepseek-ai/dsh/lib/bin.js", """
            const fs=require('node:fs'), cp=require('node:child_process');
            if(process.argv[2]==='--version'){console.log('fixture');process.exit(0)}
            const patches=process.argv.flatMap((v,i)=>v==='--patch'?[process.argv[i+1]]:[]);
            const pnpm=cp.execFileSync('pnpm',['--fixture'],{encoding:'utf8'}).trim();
            console.log(JSON.stringify({cwd:process.cwd(),node:process.env.FIXTURE_NODE,main:process.argv[1],
              boot:process.execArgv,patches,home:process.env.HOME,data:process.env.DSH_HOME,marker:process.env.DSH_GO_RUNTIME_ROOT,
              flags:process.argv.slice(-5),pnpm,config:fs.readFileSync(patches[1],'utf8')}));
        """.trimIndent())
        for (exe in listOf("pnpm", "pnpx")) put("usr/local/lib/node_modules/pnpm/bin/$exe.mjs", "console.log(process.argv[1]+'|'+process.env.FIXTURE_NODE)")
        return (0 until argv.length()).map { argv.getString(it).replace("{PORT}","3051") }.filterNot { it == "{GUEST_ENV}" }
    }

    private fun phoneFiles() {
        put("opt/dsh-app/phone/phone.patch.yml", PhoneGuest.PATCH_YAML + PhoneGuest.DIAGNOSTICS_PRESET_YAML)
        put("opt/dsh-app/phone/diagnostics-policy.mjs", PhoneGuest.DIAGNOSTICS_POLICY_JS)
        put("opt/dsh-app/phone/relay.cjs", PhoneGuest.RELAY_JS)
        put("opt/dsh-app/phone/skills.mjs", File(repo, "app/android/app/src/main/assets/phone/skills.mjs").readText())
        put("var/lib/dsh-app/phone/bridge.json", """{"v":1,"abstract":"fixture-only","token":"unit-sentinel"}""")
    }

    @Test fun runsPackagedLauncherBridgeAndPnpmPinnedToOneGeneration() {
        val original = buildFixture().toMutableList()
        val workspace = File(temp.root, "首次启动/共享 项目")
        assertFalse(workspace.exists())
        val legacy = File(home, ".dsh/existing").apply { parentFile!!.mkdirs(); writeText("old account data") }
        checked(install())
        val engine = File(base, "current").canonicalFile
        phoneFiles()
        put("opt/dsh-app/search.patch.yml", SessionSearchGuest.PATCH_YAML)
        put("opt/dsh-app/speech.patch.yml", SpeechGuest.PATCH_YAML)
        put("opt/dsh-app/auth/auth.patch.yml", AppAuthGuest.PATCH_YAML)
        for (name in listOf("index.mjs","bridge.mjs","siwc/oauth.mjs","siwc/store.mjs","siwc/provider.mjs")) {
            put("opt/dsh-app/auth/$name", File(repo,"app/assets/engine/auth/$name").readText())
        }
        val entries = DroidspacesRuntime.overlayEntries(true, true, true, true, true)
        checked(overlays(runA, entries))
        // A later manual refresh must not redirect a launch staged against an older generation.
        checked(install())
        assertNotEquals(engine, File(base, "current").canonicalFile)
        val withSearch = SessionSearchGuest.launchArg(original.last())!!
        original[original.lastIndex] = PhoneGuest.launchArg(SpeechGuest.launchArg(AppAuthGuest.launchArg(withSearch)!!)!!)!!
        val config = DroidspacesRuntime.Config(user="fixture", workdir=workspace.absolutePath, appId=appId)
        val plan = DroidspacesRuntime.prepare(config, original, emptyMap(), netHost=true, runId=runA)
        // Execute the exact argument vector after the host transport, without a Droidspaces binary or su.
        // The real su host shell expands these immediately before entering Droidspaces.
        // CI substitutes its own namespaces, without executing su or an Android binary.
        val flags = plan.argv.last().substringAfter("exec \"\$b\" ")
            .replace("\"\$ds_net\"", DroidspacesRuntime.shellQuote(nsNet))
            .replace("\"\$ds_user\"", DroidspacesRuntime.shellQuote(nsUid))
        val decoded = JSONArray(checked(DroidspacesCommand.run(listOf("python3", "-I", "-c", "import shlex,sys,json;print(json.dumps(shlex.split(sys.argv[1])))", flags), 5)))
        val ds = (0 until decoded.length()).map { decoded.getString(it) }
        assertEquals(listOf("--name=ubuntu","--user=fixture","--stdin","run","--","/usr/bin/python3","-I","-c"), ds.take(8))
        val call = listOf("python3", "-I", "-c", fakePasswd + ds[8]) + ds.drop(9)
        val result = JSONObject(checked(DroidspacesCommand.run(call, 15, bytes = plan.launchInput)))
        val runDir = File(base, "run-$runA")
        assertEquals(workspace.canonicalPath, result.getString("cwd"))
        assertEquals(File(base, "home").path, result.getString("home"))
        assertEquals(File(base, "data").path, result.getString("data"))
        assertEquals("droidspaces:$appId:ubuntu:$runA", result.getString("marker"))
        assertEquals(File(engine,"opt/node/bin/node").path, result.getString("node"))
        assertEquals(File(engine,"opt/dsh/node_modules/@deepseek-ai/dsh/lib/bin.js").path, result.getString("main"))
        assertEquals("--import="+File(engine,"opt/dsh-go/boot-cache.mjs").path, result.getJSONArray("boot").getString(0))
        assertEquals(File(engine,"usr/local/lib/node_modules/pnpm/bin/pnpm.mjs").path + "|" + File(engine,"opt/node/bin/node").path, result.getString("pnpm"))
        assertEquals(listOf("--host","127.0.0.1","--port","3051","--no-open"), (0..4).map { result.getJSONArray("flags").getString(it) })
        assertEquals(listOf(File(engine,"etc/dsh-app/dsh-web.patch.yml").path, File(runDir,"opt/dsh-app/phone/phone.patch.yml").path,
            File(runDir,"opt/dsh-app/speech.patch.yml").path, File(runDir,"opt/dsh-app/auth/auth.patch.yml").path,
            File(runDir,"opt/dsh-app/search.patch.yml").path), (0..4).map { result.getJSONArray("patches").getString(it) })
        assertTrue(File(runDir,"opt/dsh-app/auth/index.mjs").readText().contains(File(engine,"opt/dsh/node_modules/@deepseek-ai/dsh/lib/bin.js").path))
        assertTrue(File(runDir,"opt/dsh-app/auth/siwc/provider.mjs").readText().contains(File(engine,"opt/dsh/package.json").path))
        assertTrue(File(runDir,"opt/dsh-app/phone/skills.mjs").readText().contains(File(base,"data/skills").path))
        val yaml = result.getString("config")
        assertTrue(yaml.contains(File(runDir,"var/lib/dsh-app/phone/bridge.json").path))
        assertTrue(yaml.contains(File(runDir,"opt/dsh-app/phone/relay.cjs").path))
        assertTrue(File(runDir,"opt/dsh-app/search.patch.yml").readText().contains(File(base,"data/session-search.sqlite").path))
        assertEquals("old account data", legacy.readText())
        assertTrue(workspace.list()!!.isEmpty())
    }

    @Test fun interruptedProducerMissingPnpmAndBrokenOverlayPreservePreviousDeployment() {
        buildFixture(); checked(install())
        val old = File(base, "current").canonicalFile
        val failedTar = listOf("sh","-c","\"\$@\"; exit 7","source") + tar(DroidspacesRuntime.engineEntries)
        assertNotEquals(0, install(producer = failedTar).first)
        assertNotEquals(0, install(version = "different").first)
        assertNotEquals(0, install(until = "0").first)
        assertTrue(File(source,"usr/local/lib/node_modules/pnpm/bin/pnpx.mjs").delete())
        assertNotEquals(0, install().first)
        assertEquals(old, File(base, "current").canonicalFile)
        phoneFiles()
        val entries = DroidspacesRuntime.overlayEntries(true, false, false, false, false)
        checked(overlays(runA, entries))
        val intact = File(base,"run-$runA/var/lib/dsh-app/phone/bridge.json").readText()
        put("opt/dsh-app/phone/phone.patch.yml", "[- broken")
        assertNotEquals(0, overlays(runB, entries).first)
        assertFalse(File(base,"run-$runB").exists())
        assertEquals(intact, File(base,"run-$runA/var/lib/dsh-app/phone/bridge.json").readText())
        assertNotEquals(0, guest(DroidspacesGuest.writeData,listOf("phone-config",runB),bytes="{}".toByteArray()).first)
    }

    @Test fun unmarkedPrefixOutsideLinksAndUnknownIdentityFailClosed() {
        val outside = temp.newFolder("outside")
        val keep = File(outside,"keep").apply { writeText("untouched") }
        Files.createSymbolicLink(base.toPath(), outside.toPath())
        assertNotEquals(0, guest("scope(create=True)").first)
        assertEquals(listOf("keep"), outside.list()!!.toList())
        assertTrue(base.delete()); base.mkdir()
        assertNotEquals(0, guest("scope(create=True)").first)
        assertFalse(File(base,".owner").exists())
        assertTrue(base.delete()); checked(guest("scope(create=True); private_dir(data, True)"))
        Files.createSymbolicLink(File(base,"data/dsh-app").toPath(), outside.toPath())
        assertNotEquals(0, guest(DroidspacesGuest.writeData,listOf("diagnostic","false"),bytes="new".toByteArray()).first)
        assertEquals(listOf("keep"), outside.list()!!.toList()); assertEquals("untouched", keep.readText())
        assertNotEquals(0, guest(DroidspacesGuest.probe, net="net:[0]").first)
        assertNotEquals(0, guest(DroidspacesGuest.probe, userNs="user:[0]").first)
        val errorUid = fakePasswd.replace("pw_uid=os.geteuid()", "pw_uid=-1")
        val result = DroidspacesCommand.run(listOf("python3","-I","-c",errorUid+DroidspacesGuest.scope+"\n"+DroidspacesGuest.probe,
            appId,"ubuntu","fixture",nsNet,nsUid), 5)
        assertNotEquals(0, result.first); assertFalse(result.second.contains("\"uid\":"))
    }

    @Test fun signalOnlyExactNulFieldInThisAppContainerRunUsingPinnedPidfd() {
        buildFixture(); checked(install()); checked(overlays(runA, emptyList()))
        val proc = temp.newFolder("synthetic-proc")
        val exact = "DSH_GO_RUNTIME_ROOT=droidspaces:$appId:ubuntu:$runA"
        fun process(id: Int, fields: String) { File(proc,"$id/environ").apply { parentFile!!.mkdirs(); writeBytes(fields.toByteArray()) } }
        process(501,"TZ=UTC\u0000$exact\u0000")
        process(502,"NOTE=unrelated\n$exact\u0000")
        process(503,exact.replace(runA,runB) + "\u0000")
        process(504,exact.replace(":ubuntu:",":another:") + "\u0000")
        process(505,exact.replace(appId,"org.example.other") + "\u0000")
        val fakeProc = """
            from pathlib import Path as RealPath
            Path = lambda name: RealPath(${JSONObject.quote(proc.path)}) if name == '/proc' else RealPath(name)
            os.pidfd_open = lambda pid: pid + 10000
            os.close = lambda fd: None
            signal.pidfd_send_signal = lambda fd, sig: print('pidfd', fd, int(sig))
        """.trimIndent()
        assertEquals("pidfd 10501 15", checked(guest(fakeProc+"\n"+DroidspacesGuest.signalOwned,listOf(runA,"TERM"))))
        val gap = fakeProc + "\ndef denied(_): raise PermissionError()\nos.pidfd_open=denied\n" + DroidspacesGuest.signalOwned
        val failed = guest(gap,listOf(runA,"TERM")); assertNotEquals(0,failed.first); assertFalse(failed.second.contains("pidfd 10501"))
    }
}
