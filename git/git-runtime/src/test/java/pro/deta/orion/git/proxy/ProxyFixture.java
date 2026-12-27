package pro.deta.orion.git.proxy;

import pro.deta.orion.test.integration.git.FileTestSupport;
import org.mockito.MockSettings;
import org.mockito.MockedConstruction;
import pro.deta.orion.git.nativestorage.GitRepositories;
import pro.deta.orion.git.nativestorage.GitStorage;
import pro.deta.orion.git.nativestorage.NativeGitRepository;

import java.util.Map;

import static org.mockito.AdditionalAnswers.answer;
import static org.mockito.AdditionalAnswers.answerVoid;
import static org.mockito.Mockito.mockConstruction;
import static org.mockito.Mockito.withSettings;

final class ProxyFixture {
    final GitRepositories repositories;
    final GitStorage storage;
    final GitProxyConfiguration proxies;
    final GitRepositoryFactory bootstrap;

    ProxyFixture(GitStorage storage, Map<String, String> environment,
            BootstrapGitFetcher fetcher, BootstrapGitPusher pusher) {
        this.storage = storage;
        repositories = FileTestSupport.projects(storage);
        try (MockedConstruction<NativeBootstrapGitFetcher> fetch = mockConstruction(
                     NativeBootstrapGitFetcher.class, fetching(fetcher));
             MockedConstruction<NativeBootstrapGitPusher> push = mockConstruction(
                     NativeBootstrapGitPusher.class, pushing(pusher))) {
            bootstrap = new GitRepositoryFactory(repositories, storage, environment);
            proxies = new GitProxyConfiguration(repositories, storage);
        }
    }

    static MockSettings fetching(BootstrapGitFetcher fetcher) {
        return withSettings().defaultAnswer(answerVoid(fetcher::fetch));
    }

    static MockSettings pushing(BootstrapGitPusher pusher) {
        return withSettings().defaultAnswer(answer(pusher::push));
    }

    NativeGitRepository find(String name) {
        return repositories.find(name).valueOrFailure(name);
    }
}
