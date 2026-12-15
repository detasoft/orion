package orion.dev

import org.gradle.testfixtures.ProjectBuilder
import org.junit.Test
import orion.dev.AgentProcess.AgentOption
import orion.dev.OrionProcess.OrionOption
import orion.dev.ViteProcess.ViteOption

import static org.junit.Assert.assertThrows

class ProcessOptionsTest {
    private final root = ProjectBuilder.builder().build()

    ProcessOptionsTest() {
        ['bootstrap', 'ui', 'agentd'].each {
            ProjectBuilder.builder().withParent(root).withName(it).build()
        }
    }

    @Test
    void serverAndAgentUseTheSameEndpoints() {
        def server = new OrionProcess(root)
        server.arg(OrionOption.HTTP_PORT.value(8080))
        server.arg(OrionOption.SSH_PORT.value(2222))
        server.arg(OrionOption.GIT_PORT.value(9418))
        server.arg(OrionOption.BIND_ADDRESS.value('0.0.0.0'))
        server.arg(OrionOption.CREATE_IF_MISSING.value(true))
        server.arg(OrionOption.CONFIG.value(root.file('local config.yml')))
        def agent = new AgentProcess(root)
        agent.arg(AgentOption.SERVER.value(server))
        agent.arg(AgentOption.ALLOW_UNSECURE.value(false))

        assert server.arguments().containsAll(['--create-if-missing', root.file('local config.yml').absolutePath])
        assert server.endpoints() == '0.0.0.0 8080,2222,9418'
        assert agent.arguments() == ['--server', 'http://127.0.0.1:8080', '--ssh-port', '2222']
    }

    @Test
    void groovyRejectsForeignOptionsAndWrongValueTypes() {
        def server = new OrionProcess(root)
        def vite = new ViteProcess(root)
        vite.arg(ViteOption.HOST.value('localhost'))
        vite.arg(ViteOption.PORT.value(4173))
        assert vite.endpoints() == 'localhost 4173'
        assertThrows(MissingMethodException) { server.arg(ViteOption.PORT.value(4173)) }
        assertThrows(MissingMethodException) { vite.arg(OrionOption.HTTP_PORT.value(8000)) }
        assertThrows(ClassCastException) { OrionOption.HTTP_PORT.value('8000') }
    }
}
