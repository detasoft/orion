package orion

import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.StandardOpenOption
import org.gradle.testkit.runner.GradleRunner
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class BuildLockTest {
    @Rule public TemporaryFolder project = new TemporaryFolder()

    @Test
    void holdsLockDuringTasksAndReleasesItAfterSuccessAndConfigurationFailure() {
        Files.copy(new File('../settings.gradle').toPath(), project.root.toPath().resolve('settings.gradle'))
        def modules = ['bom', 'agent', 'build-tools', 'connectors', 'core', 'git', 'integration', 'net', 'tests']
        for (String module in modules) {
            project.newFolder(module)
        }
        File build = project.newFile('build.gradle')
        build.text = '''
            import java.nio.channels.FileChannel
            import java.nio.file.StandardOpenOption

            def path = file('.gradle/orion.lock').toPath()
            tasks.register('probe') {
                doLast {
                    FileChannel.open(path, StandardOpenOption.WRITE).withCloseable { channel ->
                        channel.tryLock()
                    }
                }
            }
        '''
        GradleRunner runner = GradleRunner.create().withProjectDir(project.root)
        runner.withArguments('help').build()
        assertReleased()
        assert runner.withArguments('probe', '--stacktrace').buildAndFail().output
                .contains('java.nio.channels.OverlappingFileLockException')
        assertReleased()
        build.text = "throw new GradleException('Configuration failed')"
        assert runner.buildAndFail().output.contains('Configuration failed')
        assertReleased()
    }

    private void assertReleased() {
        FileChannel.open(project.root.toPath().resolve('.gradle/orion.lock'), StandardOpenOption.WRITE)
                .withCloseable { channel -> assert channel.tryLock() != null }
    }
}
