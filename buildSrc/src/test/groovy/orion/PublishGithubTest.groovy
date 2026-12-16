package orion

import org.gradle.testkit.runner.GradleRunner
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class PublishGithubTest {
    @Rule public TemporaryFolder project = new TemporaryFolder()

    @Test
    void checksGitBeforeSchedulingReleaseArtifacts() {
        project.newFile('settings.gradle').text = "include 'core:bootstrap'"
        project.newFolder('core', 'bootstrap')
        project.newFile('.gitignore').text = '.gradle/\n'
        project.newFile('build.gradle').text = '''
            plugins { id 'orion.publish-github' }
            tasks.register('dist', Tar)
            project(':core:bootstrap') {
                tasks.register('cyclonedxDirectBom', Tar) { ext.jsonOutput = archiveFile }
            }
        '''
        File notes = project.newFile('notes.md')
        git('init', '-q')
        git('add', '.')
        git('commit', '--no-gpg-sign', '-qm', 'Release')
        git('tag', 'v1-SNAPSHOT')

        GradleRunner runner = GradleRunner.create().withProjectDir(project.root).withPluginClasspath()
                .withEnvironment(System.getenv() + [RELEASE_NOTES: notes.absolutePath])
                .withArguments('publishGithub', '-Prevision=1-SNAPSHOT', '--dry-run')
        String output = runner.build().output
        assert output.contains(':dist SKIPPED')
        assert output.contains(':core:bootstrap:cyclonedxDirectBom SKIPPED')

        notes.text = 'Updated notes'
        assert runner.buildAndFail().output.contains('Commit or stash working-tree changes')
        git('commit', '--no-gpg-sign', '-qam', 'Update')
        assert runner.buildAndFail().output.contains('Check out the release tag')
    }

    private void git(String... args) {
        List command = ['git', '-c', 'user.name=Test', '-c', 'user.email=test@example.org']
        Process process = new ProcessBuilder(command + args.toList()).directory(project.root).inheritIO().start()
        assert process.waitFor() == 0
    }
}
