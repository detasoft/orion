package orion

import org.gradle.testkit.runner.GradleRunner
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class PublishGithubTest {
    @Rule public TemporaryFolder project = new TemporaryFolder()

    private GradleRunner release() {
        project.newFile('settings.gradle').text = "include 'core:bootstrap'"
        project.newFolder('core', 'bootstrap')
        project.newFile('.gitignore').text = '.gradle/\nbuild/\n'
        project.newFile('build.gradle').text = '''
            plugins { id 'orion.publish-github' }
            allprojects {
                tasks.withType(Tar).configureEach {
                    from rootProject.file('notes.md')
                    destinationDirectory = layout.buildDirectory
                    archiveFileName = "${name}.tar"
                }
            }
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

        GradleRunner.create().withProjectDir(project.root).withPluginClasspath()
                .withEnvironment(System.getenv() + [RELEASE_NOTES: notes.absolutePath, GITHUB_REPO: 'test/repo',
                                                   PATH: "${project.root}:${System.getenv('PATH')}".toString()])
                .withArguments('publishGithub', '-Prevision=1-SNAPSHOT')
    }

    @Test
    void checksGitBeforeSchedulingReleaseArtifacts() {
        GradleRunner runner = release()
        runner.withArguments(runner.arguments + '--dry-run')
        String output = runner.build().output
        assert output.contains(':dist SKIPPED')
        assert output.contains(':core:bootstrap:cyclonedxDirectBom SKIPPED')

        new File(project.root, 'notes.md').text = 'Updated notes'
        assert runner.buildAndFail().output.contains('Commit or stash working-tree changes')
        git('commit', '--no-gpg-sign', '-qam', 'Update')
        assert runner.buildAndFail().output.contains('Check out the release tag')
    }

    @Test
    void publishesOnlyAfterSuccessfulReleaseLookup() {
        File gh = project.newFile('gh')
        gh.text = '''#!/bin/sh
case "$1 $2" in
    "auth status") exit 0 ;;
    "api repos/test/repo/commits/v1-SNAPSHOT") git rev-parse HEAD ;;
    "api repos/test/repo/releases?per_page=100")
        echo v1-SNAPSHOT-old
        case "$LOOKUP" in
            found) echo v1-SNAPSHOT ;;
            failed) echo "connection lost" >&2; exit 1 ;;
        esac ;;
    "release create"|"release upload") echo "$2 $3" >> build/actions ;;
    *) exit 2 ;;
esac
'''
        assert gh.setExecutable(true)
        GradleRunner runner = release()
        File actions = new File(project.root, 'build/actions')
        runner.withEnvironment(runner.environment + [LOOKUP: 'found']).build()
        runner.withEnvironment(runner.environment + [LOOKUP: 'missing']).build()
        String failure = runner.withEnvironment(runner.environment + [LOOKUP: 'failed']).buildAndFail().output
        assert failure.contains('connection lost')
        assert actions.readLines() == ['upload v1-SNAPSHOT', 'create v1-SNAPSHOT']
    }

    private void git(String... args) {
        List command = ['git', '-c', 'user.name=Test', '-c', 'user.email=test@example.org']
        Process process = new ProcessBuilder(command + args.toList()).directory(project.root).inheritIO().start()
        assert process.waitFor() == 0
    }
}
