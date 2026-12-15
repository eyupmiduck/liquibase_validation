package io.github.eyupmiduck.changelogvalidator;

import io.github.eyupmiduck.changelogvalidator.testing.PostgresTestBase;
import org.testcontainers.images.builder.ImageFromDockerfile;

/**
 * Builds the PostgreSQL image with the {@code plpgsql_check} extension once per
 * JVM, so the analyser test and the {@code PlpgsqlCheckContract} self-test share
 * the same built image instead of installing Debian packages twice.
 *
 * <p>The Debian base tag is derived from the {@code postgres.image} the tests run
 * against, with any variant suffix removed (for example {@code 19rc1-alpine} to
 * {@code 19rc1}); the stock Alpine tag has no {@code plpgsql_check} package.
 */
public final class PlpgsqlCheckImage {

    private static String imageName;

    private PlpgsqlCheckImage() {
    }

    /**
     * Returns the built image's local name, building it on first use.
     *
     * @return the Docker image reference
     */
    public static synchronized String name() {
        if (imageName == null) {
            imageName = definition().get();
        }
        return imageName;
    }

    /**
     * Defines the image: the PostgreSQL Debian image plus the matching
     * {@code plpgsql_check} package.
     *
     * @return the image definition
     */
    public static ImageFromDockerfile definition() {
        String tag = baseTag();
        String name = "liquibase-validation-plpgsql-check-"
                + tag.replaceAll("[^A-Za-z0-9_.-]", "-");
        return new ImageFromDockerfile(name, false)
                .withDockerfileFromBuilder(builder -> builder
                        .from("postgres:" + tag)
                        .run("apt-get update"
                                + " && apt-get install -y --no-install-recommends postgresql-"
                                + majorVersion() + "-plpgsql-check"
                                + " && rm -rf /var/lib/apt/lists/*")
                        .build());
    }

    /**
     * Returns the PostgreSQL tag the tests run against, without a variant
     * suffix.
     *
     * @return the base tag
     */
    public static String baseTag() {
        return baseTag(System.getProperty(
                PostgresTestBase.POSTGRES_IMAGE_PROPERTY, PostgresTestBase.DEFAULT_POSTGRES_IMAGE));
    }

    /**
     * Returns the version tag of an image reference such as {@code
     * postgres:19rc1-alpine} or {@code postgres:19rc1-alpine@sha256:...}, with
     * any variant suffix removed. A digest is not part of the tag.
     *
     * @param image the image reference
     * @return the base tag
     */
    public static String baseTag(String image) {
        int digest = image.indexOf('@');
        String withoutDigest = digest < 0 ? image : image.substring(0, digest);
        int slash = withoutDigest.lastIndexOf('/');
        int colon = withoutDigest.lastIndexOf(':');
        String tag = colon > slash ? withoutDigest.substring(colon + 1) : "latest";
        int suffix = tag.indexOf('-');
        return suffix < 0 ? tag : tag.substring(0, suffix);
    }

    /**
     * The PostgreSQL major version, used for the Debian package name; a
     * pre-release tag such as {@code 19rc1} yields {@code 19}.
     *
     * @return the major version
     */
    public static String majorVersion() {
        String tag = baseTag();
        int end = 0;
        while (end < tag.length() && Character.isDigit(tag.charAt(end))) {
            end++;
        }
        return tag.substring(0, end);
    }
}
