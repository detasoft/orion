package orion.dev

import org.gradle.testfixtures.ProjectBuilder
import org.junit.Test

import static org.junit.Assert.assertThrows

class ProcessOptionsTest {
    private final root = ProjectBuilder.builder().build()

    ProcessOptionsTest() {
        ['core:bootstrap', 'net:frontend:ui', 'agent:agentd'].each { path ->
            def parent = root
            for (String segment : path.split(':')) {
                parent = ProjectBuilder.builder().withParent(parent).withName(segment).build()
            }
        }
        root.pluginManager.apply('orion.dev-tools')
    }

    @Test
    void registersLaunchTasksInTheProjectThatAppliesThePlugin() {
        def local = ProjectBuilder.builder().withParent(root).withName('local-run').build()
        local.pluginManager.apply('orion.dev-tools')
        def server = local.orion {}
        local.agent { backend = server }
        local.vite { backend = server }

        assert local.tasks.names.containsAll(['runServer', 'runAgent', 'runVite'])
    }

    @Test
    void serverAndAgentUseTheSameEndpoints() {
        def server = root.orion {
            httpPort = 8080
            sshPort = 2222
            gitPort = 9418
            bindAddress = '0.0.0.0'
            createIfMissing = true
            config = root.file('local config.yml')
        }
        def agent = root.agent {
            backend = server
            allowUnsecure = false
        }

        assert server.arguments() == ['run', '--create-if-missing', '--config', root.file('local config.yml').absolutePath,
                                      '--bind-address', '0.0.0.0', '--http-port', '8080',
                                      '--ssh-port', '2222', '--git-port', '9418']
        assert server.endpoints() == '0.0.0.0 8080,2222,9418'
        assert agent.arguments() == ['--server', 'http://127.0.0.1:8080', '--ssh-port', '2222']
    }

    @Test
    void passesBaseDirectoryAsOneArgument() {
        def directory = root.file('local data/orion')
        def server = root.orion {
            baseDir = directory
            bindAddress = 'localhost'
            httpPort = 8000
            sshPort = 8022
            gitPort = 9419
        }
        assert server.arguments().take(3) == ['run', '--base-dir', directory.absolutePath]
    }

    @Test
    void viteUsesItsOwnProperties() {
        def vite = root.vite {
            host = 'localhost'
            port = 4173
        }
        assert vite.endpoints() == 'localhost 4173'
    }

    @Test
    void rejectsForeignProperties() {
        assertThrows(MissingPropertyException) { root.orion { open = true } }
        assertThrows(MissingPropertyException) { root.vite { httpPort = 8000 } }
    }

    @Test
    void rejectsStringPort() {
        assertThrows(org.codehaus.groovy.runtime.typehandling.GroovyCastException) {
            root.orion { httpPort = '8000' }
        }
    }
}
