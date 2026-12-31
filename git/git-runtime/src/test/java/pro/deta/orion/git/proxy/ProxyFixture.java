package pro.deta.orion.git.proxy;

import pro.deta.orion.git.nativestorage.GitRepositories;
import pro.deta.orion.git.nativestorage.GitStorage;
import pro.deta.orion.git.nativestorage.NativeGitRepository;
import pro.deta.orion.git.parser.v2.GitRepository;
import pro.deta.orion.git.parser.v2.data.RefUpdate;
import pro.deta.orion.git.parser.v2.data.RefUpdateResult;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.spy;

final class ProxyFixture {
    final GitRepositories repositories;
    final GitStorage storage;
    final GitProxyConfiguration proxies;
    final GitRepositoryFactory bootstrap;

    ProxyFixture(GitStorage storage, Map<String, String> environment,
            BootstrapGitFetcher fetcher, BootstrapGitPusher pusher) {
        this.storage = storage;
        repositories = new GitRepositories();
        bootstrap = spy(new GitRepositoryFactory(storage, environment));
        doAnswer(call -> {
            ProxyNativeGitRepository proxy = (ProxyNativeGitRepository) call.callRealMethod();
            return new ProxyNativeGitRepository(proxy.name(), proxy.location(), proxy.eventSource(),
                    transport(call.getArgument(2), proxy.location(), proxy.eventSource(), fetcher, pusher));
        }).when(bootstrap).create(any(), any(), any(BootstrapGitTransportFactory.class));
        proxies = new GitProxyConfiguration(bootstrap, repositories);
    }

    static BootstrapGitTransportFactory transport(BootstrapGitTransportFactory factory, GitUrl location,
            NativeGitRepository cache,
            BootstrapGitFetcher fetcher, BootstrapGitPusher pusher) {
        BootstrapGitTransportFactory stub = spy(factory);
        doAnswer(call -> {
            GitRepository peer = factory.peer();
            return new GitRepository() {
                public Map<String, String> refs() {
                    return cache.refs();
                }

                public void fetch(Fetch selection) throws java.io.IOException {
                    fetcher.fetch(location, peer, cache);
                    selection.wants(refs());
                }

                public PushResult push(UpdateSelection selection, boolean atomic, PackSource source)
                        throws java.io.IOException {
                    List<RefUpdate> updates = selection.select(refs());
                    List<Boolean> accepted = pusher.push(location, peer, cache, source, updates, atomic);
                    List<RefUpdateResult> results = new ArrayList<>();
                    for (int i = 0; i < accepted.size(); i++) {
                        results.add(new RefUpdateResult(updates.get(i), accepted.get(i)
                                ? RefUpdateResult.Status.APPLIED : RefUpdateResult.Status.EXPECTED_OLD_MISMATCH,
                                Optional.empty()));
                    }
                    return new PushResult(refs(), "ok", results);
                }
            };
        }).when(stub).peer();
        return stub;
    }

    NativeGitRepository find(String name) {
        return repositories.find(name).valueOrFailure(name);
    }
}
