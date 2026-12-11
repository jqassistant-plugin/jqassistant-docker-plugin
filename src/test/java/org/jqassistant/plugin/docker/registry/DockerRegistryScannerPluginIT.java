package org.jqassistant.plugin.docker.registry;

import static java.util.Collections.emptyMap;
import static java.util.Collections.sort;
import static java.util.Comparator.comparingInt;
import static java.util.stream.Collectors.toList;
import static java.util.stream.Collectors.toMap;
import static org.assertj.core.api.Assertions.assertThat;

import java.net.MalformedURLException;
import java.net.URL;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutionException;
import org.jqassistant.plugin.docker.api.model.DockerBlobDescriptor;
import org.jqassistant.plugin.docker.api.model.DockerConfigDescriptor;
import org.jqassistant.plugin.docker.api.model.DockerImageDescriptor;
import org.jqassistant.plugin.docker.api.model.DockerLayerDescriptor;
import org.jqassistant.plugin.docker.api.model.DockerManifestDescriptor;
import org.jqassistant.plugin.docker.api.model.DockerRegistryDescriptor;
import org.jqassistant.plugin.docker.api.model.DockerRepositoryDescriptor;
import org.jqassistant.plugin.docker.api.model.DockerTagDescriptor;
import org.jqassistant.plugin.docker.api.scope.DockerScope;
import org.jqassistant.plugin.docker.impl.scanner.registry.client.model.Manifest;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.images.builder.ImageFromDockerfile;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import com.buschmais.jqassistant.core.test.plugin.AbstractPluginIT;
import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.exception.NotFoundException;
import com.github.dockerjava.api.model.ExposedPort;
import com.github.dockerjava.api.model.PortBinding;
import com.github.dockerjava.api.model.Ports;

import lombok.extern.slf4j.Slf4j;

@Slf4j
@Testcontainers(disabledWithoutDocker = true)
class DockerRegistryScannerPluginIT extends AbstractPluginIT {

    /**
     * System property for the host port the registry container is bound to.
     * <p>
     * A fixed port allows declaring the registry as insecure (plain HTTP) for container engines which do not trust localhost registries by default, e.g.
     * podman via ~/.config/containers/registries.conf:
     *
     * <pre>
     * [[registry]]
     * location = "localhost:5050"
     * insecure = true
     * </pre>
     */
    private static final String REGISTRY_PORT_PROPERTY = "jqassistant.docker.it.registry.port";

    private static final int DEFAULT_REGISTRY_PORT = 5050;

    private static final int REGISTRY_CONTAINER_PORT = 5000;

    private static final List<String> LAYER_MEDIA_TYPES = List.of("application/vnd.docker.image.rootfs.diff.tar.gzip",
            "application/vnd.oci.image.layer.v1.tar+gzip");

    @Container
    public GenericContainer<?> registry = new GenericContainer<>("registry:latest").withExposedPorts(REGISTRY_CONTAINER_PORT)
            .withCreateContainerCmdModifier(cmd -> cmd.getHostConfig()
                    .withPortBindings(new PortBinding(Ports.Binding.bindPort(getRegistryPort()), new ExposedPort(REGISTRY_CONTAINER_PORT))));

    private static int getRegistryPort() {
        return Integer.getInteger(REGISTRY_PORT_PROPERTY, DEFAULT_REGISTRY_PORT);
    }

    private DockerClient dockerClient;

    private String repositoryUrl;

    @BeforeEach
    void setup() {
        this.dockerClient = registry.getDockerClient();
        this.repositoryUrl = registry.getHost() + ":" + registry.getFirstMappedPort();
    }

    @Test
    void scanRepositoryWithSingleTag() throws MalformedURLException, ExecutionException, InterruptedException {
        createAndPushTestImage("Earth", "test-repository", "latest");
        DockerRegistryDescriptor registry = scanRegistry();

        store.beginTransaction();
        assertThat(registry.getUrl()).isEqualTo("http://" + repositoryUrl);
        List<DockerRepositoryDescriptor> repositories = registry.getRepositories();
        assertThat(repositories.size()).isEqualTo(1);
        DockerRepositoryDescriptor repository = repositories.get(0);
        assertThat(repository.getName()).isEqualTo("test-repository");
        List<DockerTagDescriptor> tags = repository.getTags();
        assertThat(tags.size()).isEqualTo(1);
        DockerTagDescriptor tagDescriptor = tags.get(0);
        assertThat(tagDescriptor.getName()).isEqualTo("latest");
        verifyManifest(tagDescriptor.getManifest());

        List<DockerBlobDescriptor> blobs = registry.getBlobs();
        assertThat(blobs.size()).isEqualTo(2);
        assertThat(blobs).allMatch(blob -> blob.getDigest().startsWith("sha256:"));
        assertThat(blobs).allMatch(blob -> LAYER_MEDIA_TYPES.contains(blob.getMediaType()));
        assertThat(blobs).allMatch(blob -> blob.getSize() > 0);
        assertThat(blobs).allMatch(blob -> blob.getRegistry().equals(registry));

        // Images are created from the Docker specific "Image" field of the configuration, which is not contained in OCI image configurations
        List<DockerImageDescriptor> images = registry.getImages();
        if (Manifest.MEDIA_TYPE.equals(tagDescriptor.getManifest().getMediaType())) {
            assertThat(images.size()).isEqualTo(1);
            DockerImageDescriptor image = images.get(0);
            assertThat(image.getDigest()).startsWith("sha256:");
            assertThat(image.getRegistry()).isEqualTo(registry);
        } else {
            assertThat(images).isEmpty();
        }

        store.commitTransaction();
    }

    @Test
    void scanDifferentRepositoriesWithSharedBlob() throws MalformedURLException, ExecutionException, InterruptedException {
        createAndPushTestImage("Earth", "test-repository1", "1.0");
        createAndPushTestImage("Earth", "test-repository2", "1.0");
        DockerRegistryDescriptor registry = scanRegistry();

        store.beginTransaction();
        Map<String, DockerRepositoryDescriptor> repositories = registry.getRepositories().stream()
                .collect(toMap(repository -> repository.getName(), repository -> repository));
        assertThat(repositories.size()).isEqualTo(2);

        List<DockerBlobDescriptor> registryBlobs = registry.getBlobs();
        assertThat(registryBlobs.size()).isGreaterThanOrEqualTo(2);

        verifyLayers(repositories, "test-repository1", registryBlobs);
        verifyLayers(repositories, "test-repository2", registryBlobs);

        store.commitTransaction();
    }

    private void verifyLayers(Map<String, DockerRepositoryDescriptor> repositories, String repository, List<DockerBlobDescriptor> registryBlobs) {
        List<DockerLayerDescriptor> layers = repositories.get(repository).getTags().stream().flatMap(tag -> tag.getManifest().getDeclaresLayers().stream())
                .collect(toList());
        assertThat(layers).hasSize(2);
        sort(layers, comparingInt(DockerLayerDescriptor::getIndex));

        DockerLayerDescriptor layer0 = layers.get(0);
        DockerLayerDescriptor layer1 = layers.get(1);

        assertThat(registryBlobs).contains(layer0.getBlob());
        assertThat(layer0.getParentLayer()).isNull();
        assertThat(registryBlobs).contains(layer1.getBlob());
        assertThat(layer1.getParentLayer()).isEqualTo(layer0);
    }

    @Test
    void incrementalScanNewTag() throws MalformedURLException, ExecutionException, InterruptedException {
        createAndPushTestImage("Earth", "test-repository", "1.0");
        DockerRegistryDescriptor registryDescriptor1 = scanRegistry();
        store.beginTransaction();
        DockerManifestDescriptor manifest1 = registryDescriptor1.getRepositories().get(0).getTags().get(0).getManifest();
        store.commitTransaction();

        createAndPushTestImage("Mars", "test-repository", "2.0");
        DockerRegistryDescriptor registryDescriptor2 = scanRegistry();
        assertThat(registryDescriptor1).isEqualTo(registryDescriptor2);

        store.beginTransaction();
        List<DockerTagDescriptor> tags = registryDescriptor2.getRepositories().get(0).getTags();
        assertThat(tags.size()).isEqualTo(2);
        Map<String, DockerManifestDescriptor> manifestsByTag = tags.stream().collect(toMap(tag -> tag.getName(), tag -> tag.getManifest()));
        assertThat(manifestsByTag).hasSize(2);
        assertThat(manifestsByTag.get("1.0")).isEqualTo(manifest1);
        DockerManifestDescriptor manifest2 = manifestsByTag.get("2.0");
        assertThat(manifest1).isNotEqualTo(manifest2);
        store.commitTransaction();
    }

    @Test
    void incrementalScanKeepTag() throws MalformedURLException, ExecutionException, InterruptedException {
        createAndPushTestImage("Earth", "test-repository", "latest");
        DockerRegistryDescriptor registryDescriptor1 = scanRegistry();
        store.beginTransaction();
        DockerManifestDescriptor manifest1 = registryDescriptor1.getRepositories().get(0).getTags().get(0).getManifest();
        store.commitTransaction();

        createAndPushTestImage("Mars", "test-repository", "latest");
        DockerRegistryDescriptor registryDescriptor2 = scanRegistry();
        assertThat(registryDescriptor1).isEqualTo(registryDescriptor2);

        store.beginTransaction();
        List<DockerTagDescriptor> tags = registryDescriptor2.getRepositories().get(0).getTags();
        assertThat(tags.size()).isEqualTo(1);
        DockerTagDescriptor tagDescriptor = tags.get(0);
        assertThat(tagDescriptor.getName()).isEqualTo("latest");
        DockerManifestDescriptor manifest2 = tagDescriptor.getManifest();
        assertThat(manifest1).isEqualTo(manifest2);
        assertThat(manifest1.getPreviousManifest()).isNull();
        store.commitTransaction();
    }

    @Test
    void incrementalScanUpdateTag() throws MalformedURLException, ExecutionException, InterruptedException {
        createAndPushTestImage("Earth", "test-repository", "latest");
        DockerRegistryDescriptor registryDescriptor1 = scanRegistry();
        store.beginTransaction();
        DockerManifestDescriptor manifest1 = registryDescriptor1.getRepositories().get(0).getTags().get(0).getManifest();
        store.commitTransaction();

        createAndPushTestImage("Mars", "test-repository", "latest");
        Map<String, Object> properties = new HashMap<>();
        properties.put("docker.repository.updateExistingTags", true);
        DockerRegistryDescriptor registryDescriptor2 = scanRegistry(properties);
        assertThat(registryDescriptor1).isEqualTo(registryDescriptor2);

        store.beginTransaction();
        List<DockerTagDescriptor> tags = registryDescriptor2.getRepositories().get(0).getTags();
        assertThat(tags.size()).isEqualTo(1);
        DockerTagDescriptor tagDescriptor = tags.get(0);
        assertThat(tagDescriptor.getName()).isEqualTo("latest");
        DockerManifestDescriptor manifest2 = tagDescriptor.getManifest();
        assertThat(manifest1).isNotEqualTo(manifest2);
        assertThat(manifest2.getPreviousManifest()).isEqualTo(manifest1);
        store.commitTransaction();
    }

    /**
     * Builds a test image, pushes it to the registry container and removes the local images afterwards.
     * <p>
     * All local image references are fully qualified: removing an image by a short name (e.g. "test-repository:latest") is ambiguous for podman, which
     * may resolve it to another image with the same repository suffix (e.g. "localhost:12345/test-repository:latest").
     */
    private void createAndPushTestImage(String value, String repository, String tag) throws InterruptedException, ExecutionException {
        String localImage = "docker.io/library/" + repository + ":" + tag;
        String registryRepository = repositoryUrl + "/" + repository;
        String registryImage = registryRepository + ":" + tag;
        ImageFromDockerfile image = new ImageFromDockerfile(localImage, false).withDockerfileFromBuilder(
                builder -> builder.from("alpine:3.2").run("echo", value, ">", "hello.txt").user("helloworld").workDir("/home/helloworld")
                        .cmd("echo", "Hello", value).expose(80, 8080).volume("/data", "/log").label("label1", "value1").label("label2", "value2").build());
        try {
            image.get();
            dockerClient.tagImageCmd(localImage, registryRepository, tag).exec();
            dockerClient.pushImageCmd(registryImage).start().awaitCompletion();
        } finally {
            removeImage(registryImage);
            removeImage(localImage);
        }
    }

    private void removeImage(String image) {
        try {
            dockerClient.removeImageCmd(image).exec();
        } catch (NotFoundException e) {
            log.debug("Image '{}' does not exist, skipping removal.", image);
        }
    }

    private DockerRegistryDescriptor scanRegistry() throws MalformedURLException {
        return scanRegistry(emptyMap());
    }

    private DockerRegistryDescriptor scanRegistry(Map<String, Object> properties) throws MalformedURLException {
        String url = "http://" + repositoryUrl;
        return getScanner(properties).scan(new URL(url), url, DockerScope.REGISTRY);
    }

    private void verifyManifest(DockerManifestDescriptor manifestDescriptor) {
        assertThat(manifestDescriptor).isNotNull();
        assertThat(manifestDescriptor.getPreviousManifest()).isNull();
        assertThat(manifestDescriptor.getDigest()).startsWith("sha256:");
        // Docker v2 manifest (e.g. podman, Docker with classic image store) or OCI manifest (e.g. Docker with containerd image store)
        assertThat(manifestDescriptor.getMediaType()).isIn(Manifest.MEDIA_TYPE, Manifest.OCI_MEDIA_TYPE);
        assertThat(manifestDescriptor.getSize()).isPositive();
        assertThat(manifestDescriptor.getArchitecture()).isNotBlank();
        assertThat(manifestDescriptor.getCreated()).isPositive();
        assertThat(manifestDescriptor.getDigest()).isNotBlank().startsWith("sha256:");
        assertThat(manifestDescriptor.getDockerVersion()).doesNotContainOnlyWhitespaces();
        assertThat(manifestDescriptor.getOs()).isEqualTo("linux");
        verifyDockerConfig(manifestDescriptor.getDockerConfig());
    }

    private void verifyDockerConfig(DockerConfigDescriptor dockerConfig) {
        assertThat(dockerConfig).isNotNull();
        assertThat(dockerConfig.isArgsEscaped()).isNotEqualTo(Boolean.FALSE); // either null or true
        // Docker specific settings are not contained in OCI image configurations, i.e. either null or false
        assertThat(dockerConfig.isAttachStderr()).isNotEqualTo(Boolean.TRUE);
        assertThat(dockerConfig.isAttachStdin()).isNotEqualTo(Boolean.TRUE);
        assertThat(dockerConfig.isAttachStdout()).isNotEqualTo(Boolean.TRUE);
        assertThat(dockerConfig.getCmd()).isEqualTo(new String[] { "echo", "Hello", "Earth" });
        assertThat(dockerConfig.getDomainName()).isNullOrEmpty();
        String[] env = dockerConfig.getEnv();
        assertThat(env).hasSize(1);
        assertThat(env[0]).startsWith("PATH");
        assertThat(dockerConfig.getExposedPorts()).isEqualTo(new String[] { "80/tcp", "8080/tcp" });
        Map<String, String> labels = dockerConfig.getLabels().stream().collect(toMap(label -> label.getName(), label -> label.getValue()));
        assertThat(labels).containsEntry("label1", "value1").containsEntry("label2", "value2");
        assertThat(dockerConfig.isOpenStdin()).isNotEqualTo(Boolean.TRUE);
        assertThat(dockerConfig.isStdinOnce()).isNotEqualTo(Boolean.TRUE);
        assertThat(dockerConfig.isTty()).isNotEqualTo(Boolean.TRUE);
        assertThat(dockerConfig.getUser()).isEqualTo("helloworld");
        assertThat(dockerConfig.getWorkingDir()).isEqualTo("/home/helloworld");
        assertThat(dockerConfig.getVolumes()).isEqualTo(new String[] { "/data", "/log" });
    }

}
