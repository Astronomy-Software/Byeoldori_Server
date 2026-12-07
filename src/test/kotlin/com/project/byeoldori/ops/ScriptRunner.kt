package com.project.byeoldori.ops

import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit

/**
 * 운영 셸 스크립트를 테스트에서 돌리는 도우미.
 * - bash 를 찾지 못하면(윈도에 Git Bash 가 없는 경우 등) null → 호출부가 Assumptions 로 건너뛴다. CI(ubuntu)에는 항상 있다.
 * - 윈도 체크아웃은 CRLF 라 bash 가 못 읽으므로 줄 끝을 LF 로 바꾼 사본을 돌린다.
 * - 가짜 명령(docker·curl 등)은 [fakeBin] 폴더에 두고 PATH 앞에 붙인다. 경로 환경변수는 bash 쪽에서 POSIX 경로로 바꾼다.
 */
object ScriptRunner {

    data class Result(val code: Int, val out: String, val err: String)

    private val isWindows = System.getProperty("os.name").lowercase().contains("win")

    val bash: String? by lazy {
        val candidates = buildList {
            System.getenv("BASH_FOR_TESTS")?.let { add(it) }
            if (isWindows) {
                add("C:\\Program Files\\Git\\bin\\bash.exe")
                add("C:\\Program Files\\Git\\usr\\bin\\bash.exe")
            } else {
                add("/bin/bash"); add("/usr/bin/bash"); add("bash")
            }
        }
        candidates.firstOrNull { works(it) }
    }

    private fun works(bin: String): Boolean = try {
        if (bin.contains(File.separatorChar) && !File(bin).exists()) false
        else {
            val p = ProcessBuilder(bin, "-c", "echo ok").redirectErrorStream(true).start()
            p.waitFor(20, TimeUnit.SECONDS) && p.inputStream.readBytes().decodeToString().trim() == "ok"
        }
    } catch (e: Exception) {
        false
    }

    private fun slash(p: Path) = p.toAbsolutePath().toString().replace('\\', '/')

    /** 레포 스크립트를 LF 로 바꿔 [dir] 에 복사한다. */
    fun lfCopy(repoPath: String, dir: Path): Path {
        val text = File(repoPath).readText().replace("\r\n", "\n")
        return dir.resolve(File(repoPath).name).also { Files.writeString(it, text) }
    }

    /** 가짜 명령을 만든다(LF, 실행 권한). */
    fun writeFake(binDir: Path, name: String, body: String) {
        Files.createDirectories(binDir)
        val f = binDir.resolve(name)
        Files.writeString(f, "#!/usr/bin/env bash\n" + body.trimIndent().replace("\r\n", "\n") + "\n")
        f.toFile().setExecutable(true)
    }

    /**
     * [script] 를 bash 로 돌린다. [pathEnv] 에 든 환경변수 값은 경로라 bash 안에서 POSIX 경로로 바꾼다.
     * [fakeBin] 이 있으면 PATH 맨 앞에 붙인다.
     */
    fun run(
        script: Path,
        args: List<String> = emptyList(),
        env: Map<String, String> = emptyMap(),
        pathEnv: Map<String, Path> = emptyMap(),
        fakeBin: Path? = null,
        workDir: Path,
    ): Result {
        val bin = bash ?: error("bash 없음")
        val wrapper = workDir.resolve("run-wrapper.sh")
        Files.writeString(
            wrapper,
            """
            to_posix() { if command -v cygpath >/dev/null 2>&1; then cygpath -u "${'$'}1"; else printf '%s' "${'$'}1"; fi; }
            for v in ${pathEnv.keys.joinToString(" ")} ; do export "${'$'}v=${'$'}(to_posix "${'$'}{!v}")"; done
            if [ -n "${'$'}{WRAP_FAKE_BIN:-}" ]; then export PATH="${'$'}(to_posix "${'$'}WRAP_FAKE_BIN"):${'$'}PATH"; fi
            s="${'$'}(to_posix "${'$'}1")"; shift
            exec bash "${'$'}s" "${'$'}@"
            """.trimIndent().replace("\r\n", "\n") + "\n"
        )
        val pb = ProcessBuilder(listOf(bin, slash(wrapper), slash(script)) + args).directory(workDir.toFile())
        pb.environment().putAll(env)
        pathEnv.forEach { (k, v) -> pb.environment()[k] = slash(v) }
        fakeBin?.let { pb.environment()["WRAP_FAKE_BIN"] = slash(it) }
        pb.environment()["LC_ALL"] = "C.UTF-8"
        val outFile = workDir.resolve("stdout.txt").toFile()
        val errFile = workDir.resolve("stderr.txt").toFile()
        pb.redirectOutput(outFile).redirectError(errFile)
        val p = pb.start()
        check(p.waitFor(120, TimeUnit.SECONDS)) { p.destroyForcibly(); "스크립트 시간 초과: $script" }
        return Result(p.exitValue(), outFile.readText(Charsets.UTF_8).replace("\r\n", "\n"), errFile.readText(Charsets.UTF_8))
    }
}
