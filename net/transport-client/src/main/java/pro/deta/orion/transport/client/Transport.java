package pro.deta.orion.transport.client;

/**
 * A connection target bound to one address and its credentials. The concrete type follows from the URI scheme;
 * callers select the capability they need with {@code instanceof} or a {@code switch} on the type.
 */
public sealed interface Transport permits HttpTransport, LocalTransport, SshTransport, TcpTransport {
}
