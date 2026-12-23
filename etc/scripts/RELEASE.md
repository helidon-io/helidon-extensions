# Releasing Helidon Extensions

These are the steps for releasing Helidon Extensions. These steps
will use release 27.0.1 in examples. Of course, you are not releasing
27.0.1, so make sure to change that release number to your release
number when copy/pasting.

Extensions support two release workflows:

1. Individual: you release one extension
2. Sets: you release a set of extensions under a common version

## Overview

High-level steps for doing a release:

1. Create a release branch
   - Individual extension: `<extension>/release-<version>`
   - Set of extensions: `sets/<set-name>/release-<version>`
2. Push release branch to remote
   - This will trigger a build and a Maven release to the [Central Publishing Portal](https://central.sonatype.org/publish/publish-portal-guide/).
3. Verify bits in Central Publishing Portal and then publish them
4. Increment version in the codeline branch

## Defining an Extension Set

To release a set of extensions under a common version you must define a extension set.

To define an extension set create a text file named `etc/releases/<set-name>.txt` that lists
the extensions in the set one per line. For example:

```
printf '%s\n' eureka messaging/kafka > etc/releases/myset.txt
```

This example defines an extension set named `myset` that consists of two extensions:
"eureka" and "messaging/kafka". Note that you must explicitly list each extension
individually using the full extension name. There is no support for grouping
directories (like just `messaging`).

If an extension set is not already defined for the set of extensions you
want to release then create one and check it in so you can reference it later.

## Steps in detail

1. Create local release branch and push to remote.

   For an individual extension release:
 
    ```shell
    git checkout -b eureka/release-27.0.1
    # Update version only if needed
    ./etc/scripts/release.sh update_version --extension=eureka --version=27.0.1-SNAPSHOT
    git commit -a -m "Update Helidon Extensions Eureka version to 27.0.1-SNAPSHOT"
    git push origin eureka/release-27.0.1
    ```
   For an extension set:
 
    ```shell
    git checkout -b sets/myset/release-27.0.1
    # Update versions only if needed
    ./etc/scripts/release.sh update_version --extension-set=etc/releases/myset.txt --version=27.0.1-SNAPSHOT
    git add extensions/eureka extensions/messaging/kafka
    git commit -m "Prepare myset extension release"
    git push origin sets/myset/release-27.0.1
    ```

2. Wait for release build to complete:

   https://github.com/helidon-io/helidon-extensions/actions/workflows/release.yaml

3. Check Central Portal for deployment
    1. In browser go to: https://central.sonatype.com/publishing and log in.
    2. Click on Deployments tab, you should see the Deployment listed (io-helidon-extensions-*)
    3. Status should be "Validated". You can explore the Deployment Info to see staged artifacts
    4. You can test against the staged bits. See [Staging Repository Profile](#staging-repository-profile).

4. Make a PR to update the version in the codeline branch to the next version
    ```shell
    git checkout -b eureka/update_version_27.0.2-SNAPSHOT
    # One extension
    ./etc/scripts/release.sh update_version --extension=eureka --version=27.0.2-SNAPSHOT
    # Multiple extensions
    ./etc/scripts/release.sh update_version --extension-set=etc/releases/myset.txt --version=27.0.2-SNAPSHOT
    git commit -a -m "Update Helidon Extensions Eureka version to 27.0.2-SNAPSHOT"
    git push myfork eureka/update_version_27.0.2-SNAPSHOT
    ```

# Staging Repository Profile

To pull artifacts from the Central Portal staging repository add this to your `settings.xml`:

`DEPLOYMENT_ID` must be set to the deployment ID displayed in the Sonatype Publishing Portal
for the deployment to test.

The BEARER_TOKEN must be that for the user that uploaded the release.
For general information concerning BEARER_TOKEN see
* https://central.sonatype.org/publish/generate-portal-token/
* https://central.sonatype.org/publish/publish-portal-api/#authentication-authorization
* https://central.sonatype.org/publish/publish-portal-api/#manually-testing-a-deployment-bundle

```xml
  <servers>
   <server>
      <id>central.manual.testing</id>
      <configuration>
         <httpHeaders>
            <property>
               <name>Authorization</name>
               <value>Bearer ${BEARER_TOKEN}</value>
            </property>
         </httpHeaders>
      </configuration>
   </server>
</servers>

<profiles>
    <profile>
       <id>central.manual.testing</id>
       <repositories>
          <repository>
             <id>central.manual.testing</id>
             <name>Central Testing repository</name>
             <url>https://central.sonatype.com/api/v1/publisher/deployment/${env.DEPLOYMENT_ID}/download</url>
          </repository>
       </repositories>
       <pluginRepositories>
          <pluginRepository>
             <id>central.manual.testing</id>
             <name>Central Testing repository</name>
             <url>https://central.sonatype.com/api/v1/publisher/deployment/${env.DEPLOYMENT_ID}/download</url>
          </pluginRepository>
       </pluginRepositories>
    </profile>
</profiles>
```
## Directory convention

An extension is a directory containing `pom.xml` and `bom/pom.xml`, either
directly under `extensions/` or one grouping directory below it. Each extension
has its own version and declares `helidon.version` in its root POM. A grouping
POM only aggregates extensions; it is not their Maven parent or a release unit.

Jackson follows the same convention: `jackson/jackson-2` and `jackson/jackson-3`
are independent release IDs with BOM properties `jackson.jackson-2.extension.version`
and `jackson.jackson-3.extension.version`. The `jackson` grouping itself is not released.

For example, Messaging connectors live in `extensions/messaging/kafka`,
`extensions/messaging/jms`, `extensions/messaging/jms-javax`, and
`extensions/messaging/pulsar`. Each uses the normal `bom` and `modules` layout,
with optional `tests` and `examples` directories. The extension
ID is its path relative to `extensions/`; no registration file is needed.

`jakarta` is one release unit with individually selectable JSON and transaction
integration modules. Its BOM, modules, tests, examples, and generated configuration reference
share the Jakarta extension version; its Helidon dependency version is managed
separately. Discovery selects it through `extensions/jakarta/bom/pom.xml` and
uses the `helidon.version` declared in its release root. A Jakarta release must
depend on final Helidon 28 artifacts; development snapshots are not release
inputs. See the [Jakarta documentation](../../extensions/jakarta/docs/README.md).
