package org.jqassistant.plugin.docker.impl.scanner.registry.client;

import static java.lang.Long.parseLong;
import static java.time.Duration.ofSeconds;
import static javax.ws.rs.core.Response.Status.Family.CLIENT_ERROR;
import static org.jqassistant.plugin.docker.impl.scanner.registry.client.ObjectMapperProvider.OBJECT_MAPPER;
import static org.jqassistant.plugin.docker.impl.scanner.registry.client.model.Manifest.HEADER_DOCKER_CONTENT_DIGEST;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URI;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import javax.ws.rs.WebApplicationException;
import javax.ws.rs.client.Client;
import javax.ws.rs.client.ClientBuilder;
import javax.ws.rs.client.WebTarget;
import javax.ws.rs.core.HttpHeaders;
import javax.ws.rs.core.MediaType;
import javax.ws.rs.core.Response;

import com.fasterxml.jackson.jaxrs.json.JacksonJsonProvider;
import lombok.extern.slf4j.Slf4j;
import net.jodah.failsafe.Failsafe;
import net.jodah.failsafe.RetryPolicy;
import org.glassfish.jersey.client.ClientProperties;
import org.jqassistant.plugin.docker.impl.scanner.registry.client.model.*;

@Slf4j
public class DockerRegistryClient implements AutoCloseable {

    public static final String USER_AGENT = "jQAssistant/2.x";

    private static final int HTTP_NOT_FOUND = 404;

    /**
     * The media types accepted for manifests, i.e. image manifests and manifest indexes (resolved to a platform specific image manifest).
     */
    private static final String[] ACCEPTED_MANIFEST_MEDIA_TYPES;

    static {
        List<String> mediaTypes = new ArrayList<>(Manifest.MEDIA_TYPES);
        mediaTypes.addAll(ManifestIndex.MEDIA_TYPES);
        ACCEPTED_MANIFEST_MEDIA_TYPES = mediaTypes.toArray(new String[0]);
    }

    /**
     * The platform which is preferred if a manifest index contains manifests for several platforms.
     */
    private static final String PREFERRED_OS = "linux";

    private static final String PREFERRED_ARCHITECTURE = "amd64";

    /**
     * Annotation and platform os used by BuildKit for attestation manifests (e.g. provenance, SBOM) in manifest indexes.
     */
    private static final String ANNOTATION_REFERENCE_TYPE = "vnd.docker.reference.type";

    private static final String REFERENCE_TYPE_ATTESTATION_MANIFEST = "attestation-manifest";

    private static final String UNKNOWN_PLATFORM = "unknown";

    private final WebTarget rootTarget;

    public DockerRegistryClient(URI uri) {
        Client client = ClientBuilder.newBuilder().register(JacksonJsonProvider.class).register(ObjectMapperProvider.class)
                .register(ManifestConfigMessageBodyReader.class).build();
        client.property(ClientProperties.CONNECT_TIMEOUT, 5000);
        client.property(ClientProperties.READ_TIMEOUT, 60000);
        this.rootTarget = client.target(uri).path("v2");
    }

    @Override
    public void close() {
    }

    public RepositoryTags getRepositoryTags(String repository) {
        return get(rootTarget.path(repository).path("tags").path("list"), RepositoryTags.class, MediaType.APPLICATION_JSON);
    }

    public Catalog getCatalog() {
        return get(rootTarget.path("_catalog"), Catalog.class, MediaType.APPLICATION_JSON);
    }

    /**
     * Returns the image manifest for a tag or digest.
     * <p>
     * Supports Docker (v2 schema 2) and OCI image manifests. If the tag or digest refers to a manifest index (OCI) or manifest list (Docker), the
     * manifest for the platform linux/amd64 is returned, or if not available the first platform specific manifest. Attestation manifests are ignored.
     *
     * @param repository
     *     The repository.
     * @param tagOrDigest
     *     The tag or digest.
     * @return The {@link Manifest} or {@link Optional#empty()} if no supported manifest is available.
     */
    public Optional<Manifest> getManifest(String repository, String tagOrDigest) {
        return getManifest(repository, tagOrDigest, true);
    }

    private Optional<Manifest> getManifest(String repository, String tagOrDigest, boolean resolveIndex) {
        WebTarget target = rootTarget.path(repository).path("manifests").path(tagOrDigest);
        Response response = get(target, Response.class, ACCEPTED_MANIFEST_MEDIA_TYPES);
        try {
            if (response.getStatusInfo().getFamily() != Response.Status.Family.SUCCESSFUL) {
                log.warn("Cannot get manifest from URI {} (HTTP status {}).", target.getUri(), response.getStatus());
                return Optional.empty();
            }
            String mediaType = getMediaType(response);
            if (Manifest.MEDIA_TYPES.contains(mediaType)) {
                Manifest manifest = readJson(response, Manifest.class);
                manifest.setDigest(response.getHeaderString(HEADER_DOCKER_CONTENT_DIGEST));
                manifest.setMediaType(mediaType);
                manifest.setSize(parseLong(response.getHeaderString(HttpHeaders.CONTENT_LENGTH)));
                return Optional.of(manifest);
            }
            if (resolveIndex && ManifestIndex.MEDIA_TYPES.contains(mediaType)) {
                ManifestIndex manifestIndex = readJson(response, ManifestIndex.class);
                Optional<ManifestIndex.Entry> entry = selectManifest(manifestIndex);
                if (entry.isPresent()) {
                    log.debug("Resolved manifest index '{}:{}' to manifest {}.", repository, tagOrDigest, entry.get());
                    return getManifest(repository, entry.get().getDigest(), false);
                }
                log.warn("Manifest index '{}:{}' does not contain a platform specific manifest.", repository, tagOrDigest);
                return Optional.empty();
            }
            log.warn("Unsupported media type '{}' of manifest '{}:{}'.", mediaType, repository, tagOrDigest);
            return Optional.empty();
        } finally {
            response.close();
        }
    }

    private static Optional<ManifestIndex.Entry> selectManifest(ManifestIndex manifestIndex) {
        if (manifestIndex.getManifests() == null) {
            return Optional.empty();
        }
        return manifestIndex.getManifests()
                .stream()
                .filter(entry -> Manifest.MEDIA_TYPES.contains(entry.getMediaType()))
                .filter(entry -> !isAttestationManifest(entry))
                // preferred platform first; min() keeps the first of equal elements, i.e. the order of the index otherwise
                .min(Comparator.comparing(entry -> !isPreferredPlatform(entry)));
    }

    private static boolean isAttestationManifest(ManifestIndex.Entry entry) {
        Map<String, String> annotations = entry.getAnnotations();
        if (annotations != null && REFERENCE_TYPE_ATTESTATION_MANIFEST.equals(annotations.get(ANNOTATION_REFERENCE_TYPE))) {
            return true;
        }
        ManifestIndex.Platform platform = entry.getPlatform();
        return platform != null && UNKNOWN_PLATFORM.equals(platform.getOs()) && UNKNOWN_PLATFORM.equals(platform.getArchitecture());
    }

    private static boolean isPreferredPlatform(ManifestIndex.Entry entry) {
        ManifestIndex.Platform platform = entry.getPlatform();
        return platform != null && PREFERRED_OS.equals(platform.getOs()) && PREFERRED_ARCHITECTURE.equals(platform.getArchitecture());
    }

    private static String getMediaType(Response response) {
        MediaType mediaType = response.getMediaType();
        return mediaType != null ? mediaType.getType() + "/" + mediaType.getSubtype() : null;
    }

    private static <T> T readJson(Response response, Class<T> type) {
        try {
            return OBJECT_MAPPER.readValue(response.readEntity(String.class), type);
        } catch (IOException e) {
            throw new UncheckedIOException("Cannot read " + type.getSimpleName() + " from " + getMediaType(response), e);
        }
    }

    public <T> Optional<T> getBlob(String repository, String digest, Class<T> type, String mediaType) {
        return getOptional(rootTarget.path(repository).path("blobs").path(digest), type, mediaType);
    }

    private <T> Optional<T> getOptional(WebTarget target, Class<T> responseType, String mediaType) {
        try {
            return Optional.of(get(target, responseType, mediaType));
        } catch (WebApplicationException e) {
            if (e.getResponse().getStatus() == HTTP_NOT_FOUND) {
                log.info("Cannot find resource with URI {}.", target.getUri());
                return Optional.empty();
            }
            throw e;
        }
    }

    private <T> T get(WebTarget target, Class<T> responseType, String... mediaTypes) {
        RetryPolicy<T> retryPolicy = new RetryPolicy<T>().handleIf(e -> {
            if (e instanceof WebApplicationException) {
                WebApplicationException interfaceException = (WebApplicationException) e;
                Response.Status.Family family = interfaceException.getResponse().getStatusInfo().getFamily();
                return family != CLIENT_ERROR;
            }
            return true;
        }).withDelay(ofSeconds(1)).withMaxRetries(3);
        return Failsafe.with(retryPolicy).get(() -> target.request(mediaTypes).header(HttpHeaders.USER_AGENT, USER_AGENT).get(responseType));
    }
}
