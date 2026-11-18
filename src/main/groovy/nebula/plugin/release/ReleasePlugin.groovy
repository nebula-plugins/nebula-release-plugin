/*
 * Copyright 2014-2019 Netflix, Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package nebula.plugin.release

import groovy.transform.CompileDynamic
import groovy.transform.PackageScope
import nebula.plugin.release.git.GitBuildService
import nebula.plugin.release.git.base.BaseReleasePlugin
import nebula.plugin.release.git.base.ReleasePluginExtension
import nebula.plugin.release.git.base.ReleaseVersion
import nebula.plugin.release.git.base.TagStrategy
import nebula.plugin.release.git.semver.SemVerStrategy
import org.gradle.api.GradleException
import org.gradle.api.Plugin
import org.gradle.api.Project
import org.gradle.api.Task
import org.gradle.api.execution.TaskExecutionGraph
import org.gradle.api.logging.Logger
import org.gradle.api.logging.Logging
import org.gradle.api.plugins.JavaPlugin
import org.gradle.api.provider.Provider
import org.gradle.api.provider.ProviderFactory
import org.gradle.api.publish.ivy.IvyPublication
import org.gradle.api.publish.ivy.plugins.IvyPublishPlugin
import org.gradle.api.publish.ivy.tasks.GenerateIvyDescriptor
import org.gradle.api.publish.maven.plugins.MavenPublishPlugin
import org.gradle.api.publish.maven.tasks.GenerateMavenPom
import org.gradle.api.tasks.TaskCollection
import org.gradle.api.tasks.TaskProvider
import org.gradle.process.ExecOperations

import javax.inject.Inject

import static nebula.plugin.release.util.ReleaseTasksUtil.*

class ReleasePlugin implements Plugin<Project> {
    public static final String DISABLE_GIT_CHECKS = 'release.disableGitChecks'
    public static final String DEFAULT_VERSIONING_STRATEGY = 'release.defaultVersioningStrategy'
    static Logger logger = Logging.getLogger(ReleasePlugin)
    static final String GROUP = 'Nebula Release'

    private final Provider<GitBuildService> gitBuildService
    private final File gitRoot
    private final ProviderFactory providers

    @CompileDynamic
    @Inject
    ReleasePlugin(Project project, ExecOperations execOperations, ProviderFactory providerFactory) {
        if (IsolatedReleaseSupport.isEnabled(providerFactory)) {
            this.gitRoot = null
            this.gitBuildService = null
            this.providers = providerFactory
            return
        }
        this.gitRoot = project.hasProperty('git.root') ? project.file(project.property('git.root')) : project.rootProject.projectDir
        providers = providerFactory
        this.gitBuildService = project.getGradle().getSharedServices().registerIfAbsent("gitBuildService", GitBuildService.class, spec -> {
            spec.getParameters().getGitRootDir().set(gitRoot)
        })
    }

    @CompileDynamic
    @Override
    void apply(Project project) {
        if (IsolatedReleaseSupport.isEnabled(providers)) {
            IsolatedReleaseSupport.apply(project)
            return
        }

        boolean isGitRepo = gitBuildService.get().isGitRepo()
        if(!isGitRepo) {
            project.version = '0.1.0-dev.0.uncommitted'
            logger.warn("Git repository not found at $gitRoot -- nebula-release tasks will not be available. Use the git.root Gradle property to specify a different directory.")
            return
        }

        if (FeatureFlags.isUnshallowEnabled(project) && gitBuildService.get().isShallowRepository()) {
            gitBuildService.get().deepenUntilTagFound('origin')
        }

        if (project == project.rootProject) {
            // Verify user git config only when using release tags and 'release.useLastTag' property is not used
            boolean shouldVerifyUserGitConfig = isReleaseTaskThatRequiresTagging(project.gradle.startParameter.taskNames) && !isUsingLatestTag(project)
            if(shouldVerifyUserGitConfig) {
                gitBuildService.get().verifyUserGitConfig()
            }

            checkForBadBranchNames()
            boolean replaceDevSnapshots = FeatureFlags.isDevSnapshotReplacementEnabled(project)

            project.plugins.apply(BaseReleasePlugin)
            ReleasePluginExtension releaseExtension = project.extensions.findByType(ReleasePluginExtension)

            SemVerStrategy defaultStrategy = replaceDevSnapshots ? NetflixOssStrategies.IMMUTABLE_SNAPSHOT(project) : NetflixOssStrategies.DEVELOPMENT(project)

            def propertyBasedStrategy = providers.gradleProperty(DEFAULT_VERSIONING_STRATEGY)
                .map { clazzName -> getPropertyBasedVersioningStrategy(clazzName) }
                .getOrNull()
            releaseExtension.with {
                versionStrategy new OverrideStrategies.NoCommitStrategy()
                versionStrategy new OverrideStrategies.ReleaseLastTagStrategy(project)
                versionStrategy new OverrideStrategies.GradlePropertyStrategy(project)
                if (propertyBasedStrategy) {
                    versionStrategy propertyBasedStrategy
                }
                versionStrategy NetflixOssStrategies.SNAPSHOT(project)
                versionStrategy NetflixOssStrategies.IMMUTABLE_SNAPSHOT(project)
                versionStrategy NetflixOssStrategies.DEVELOPMENT(project)
                versionStrategy NetflixOssStrategies.PRE_RELEASE(project)
                versionStrategy NetflixOssStrategies.FINAL(project)
                if (propertyBasedStrategy) {
                    defaultVersionStrategy = propertyBasedStrategy
                } else {
                    defaultVersionStrategy = defaultStrategy
                }
            }

            releaseExtension.with {extension ->
                tagStrategy { TagStrategy tagStrategy ->
                    tagStrategy.generateMessage = { ReleaseVersion version ->
                        StringBuilder builder = new StringBuilder()
                        builder << "Release of ${version.version}\n\n"
                        builder.toString()
                    }
                }
            }

            ReleaseExtension nebulaReleaseExtension = project.extensions.create(NEBULA_RELEASE_EXTENSION_NAME, ReleaseExtension)

            TaskProvider<ReleaseCheck> releaseCheck = project.tasks.register(RELEASE_CHECK_TASK_NAME, ReleaseCheck) {
                it.group = GROUP
                it.branchName.set(gitBuildService.map { it.currentBranch })
                it.patterns.set(nebulaReleaseExtension)
            }

            TaskProvider<Task> postReleaseTask = project.tasks.register(POST_RELEASE_TASK_NAME) {
                it.group = GROUP
                it.dependsOn project.tasks.named('release')
            }

            TaskProvider snapshotSetupTask = project.tasks.register(SNAPSHOT_SETUP_TASK_NAME) {
                it.group = GROUP
                it.dependsOn releaseCheck
            }
            TaskProvider immutableSnapshotSetupTask = project.tasks.register(IMMUTABLE_SNAPSHOT_SETUP_TASK_NAME) {
                it.group = GROUP
                it.dependsOn releaseCheck
            }
            TaskProvider devSnapshotSetupTask = project.tasks.register(DEV_SNAPSHOT_SETUP_TASK_NAME) {
                it.group = GROUP
                it.dependsOn releaseCheck
            }
            TaskProvider candidateSetupTask = project.tasks.register(CANDIDATE_SETUP_TASK_NAME) {
                it.group = GROUP
                it.dependsOn releaseCheck
                it.configure {
                    project.allprojects.each { it.status = 'candidate' }
                }
            }
            TaskProvider finalSetupTask = project.tasks.register(FINAL_SETUP_TASK_NAME) {
                it.group = GROUP
                it.dependsOn releaseCheck
                it.configure {
                    project.allprojects.each { it.status = 'release' }
                }
            }

            TaskProvider<Task> snapshotTask = project.tasks.register(SNAPSHOT_TASK_NAME) {
                it.group = GROUP
                it.dependsOn snapshotSetupTask
                it.dependsOn postReleaseTask
            }
            TaskProvider<Task> immutableSnapshotTask = project.tasks.register(IMMUTABLE_SNAPSHOT_TASK_NAME) {
                it.group = GROUP
                it.dependsOn immutableSnapshotSetupTask
                it.dependsOn postReleaseTask
            }
            TaskProvider<Task> devSnapshotTask = project.tasks.register(DEV_SNAPSHOT_TASK_NAME) {
                it.group = GROUP
                it.dependsOn devSnapshotSetupTask
                it.dependsOn postReleaseTask
            }
            TaskProvider<Task> candidateTask = project.tasks.register(CANDIDATE_TASK_NAME) {
                it.group = GROUP
                it.dependsOn candidateSetupTask
                it.dependsOn postReleaseTask
            }
            TaskProvider<Task> finalTask = project.tasks.register(FINAL_TASK_NAME) {
                it.group = GROUP
                it.dependsOn finalSetupTask
                it.dependsOn postReleaseTask
            }

            List<String> cliTasks = project.gradle.startParameter.taskNames
            def isSnapshotRelease = determineStage(project, cliTasks, releaseCheck, replaceDevSnapshots)
            checkStateForStage(isSnapshotRelease)

            if (shouldSkipGitChecks()) {
                removeReleaseAndPrepLogic(project)
            }

            project.gradle.taskGraph.whenReady { TaskExecutionGraph g ->
                if (!nebulaReleaseExtension.checkRemoteBranchOnRelease.get()) {
                    removePrepLogic(project)
                }
            }

        } else {
            if(!project.rootProject.plugins.hasPlugin(ReleasePlugin)) {
                throw new GradleException("com.netflix.nebula.release plugin should always be applied at the rootProject level")
            }
            project.version = project.rootProject.version
        }


        boolean isParent = project.rootProject.subprojects.any { it.parent == project }
        if (!isParent) {
            project.plugins.withType(JavaPlugin) {
                project.rootProject.tasks.named('release').configure {
                    it.dependsOn project.tasks.named('build')
                }
            }
        }

        project.gradle.taskGraph.whenReady { TaskExecutionGraph g ->
            List<String> tasks = [DEV_SNAPSHOT_TASK_NAME, SNAPSHOT_TASK_NAME].collect { project.getPath() + it }
            if (tasks.any { g.hasTask(it) }) {
                removeReleaseAndPrepLogic(project)
            }
        }

        configurePublishingIfPresent(project)
        configureArtifactoryGradlePluginIfPresent(project)
    }

    private Object getPropertyBasedVersioningStrategy(String clazzName) {
        try {
            return Class.forName(clazzName).getDeclaredConstructor().newInstance()
        } catch (ClassNotFoundException e) {
            logger.error("Could not initialize a versioning strategy using class: $clazzName", e)
            return null
        }
    }

    private void removeReleaseAndPrepLogic(Project project) {
        removeReleaseLogic(project)
        removePrepLogic(project)
    }

    private void removeReleaseLogic(Project project) {
        project.tasks.named('release').configure {
            it.enabled = false
        }
    }

    private void removePrepLogic(Project project) {
        project.tasks.named('prepare').configure {
            it.enabled = false
        }
    }

    private boolean determineStage(
            Project project,
                                   List<String> cliTasks,
            TaskProvider<ReleaseCheck> releaseCheck,
            boolean replaceDevSnapshots) {
        def hasSnapshot = cliTasks.contains(SNAPSHOT_TASK_NAME) || cliTasks.contains(SNAPSHOT_TASK_NAME_OPTIONAL_COLON)
        def hasDevSnapshot = cliTasks.contains(DEV_SNAPSHOT_TASK_NAME) || cliTasks.contains(DEV_SNAPSHOT_SETUP_TASK_NAME_OPTIONAL_COLON)
        def hasImmutableSnapshot = cliTasks.contains(IMMUTABLE_SNAPSHOT_TASK_NAME) || cliTasks.contains(IMMUTABLE_SNAPSHOT_TASK_NAME_OPTIONAL_COLON)
        def hasCandidate = cliTasks.contains(CANDIDATE_TASK_NAME) || cliTasks.contains(CANDIDATE_TASK_NAME_OPTIONAL_COLON)
        def hasFinal = cliTasks.contains(FINAL_TASK_NAME) || cliTasks.contains(FINAL_TASK_NAME_WITH_OPTIONAL_COLON)
        if ([hasSnapshot, hasImmutableSnapshot, hasDevSnapshot, hasCandidate, hasFinal].count { it } > 2) {
            throw new GradleException('Only one of snapshot, immutableSnapshot, devSnapshot, candidate, or final can be specified.')
        }

        def isSnapshotRelease = hasSnapshot || hasDevSnapshot || hasImmutableSnapshot || (!hasCandidate && !hasFinal)

        releaseCheck.configure {
            it.isSnapshotRelease.set(isSnapshotRelease)
        }

        if (hasFinal) {
            setupStatus(project, 'release')
            applyReleaseStage(project, 'final')
        } else if (hasCandidate) {
            setupStatus(project, 'candidate')
            applyReleaseStage(project, 'rc')
        } else if (hasImmutableSnapshot) {
            applyReleaseStage(project, 'snapshot')
        } else if (hasSnapshot) {
            applyReleaseStage(project, 'SNAPSHOT')
        } else if (hasDevSnapshot) {
            if (replaceDevSnapshots) {
                applyReleaseStage(project, 'snapshot')
            } else {
                applyReleaseStage(project, 'dev')
            }
        }

        return isSnapshotRelease
    }

    private void checkStateForStage(boolean isSnapshotRelease) {
        if (!isSnapshotRelease) {
            String status = gitBuildService.get().status
            if (!status.empty) {
                String message = new ErrorMessageFormatter().format(status)
                throw new GradleException(message)
            }
        }
    }

    private boolean shouldSkipGitChecks() {
        def disableGit = providers.gradleProperty(DISABLE_GIT_CHECKS)
            .map { it.toBoolean() }
            .getOrElse(false)
        def travis = providers.gradleProperty('release.travisci')
            .map { it.toBoolean() }
            .getOrElse(false)
        disableGit || travis
    }

    @CompileDynamic
    void setupStatus(Project project, String status) {
        project.plugins.withType(IvyPublishPlugin) {
            project.publishing {
                publications.withType(IvyPublication).configureEach {
                    descriptor.status = status
                }
            }
        }
    }

    @CompileDynamic
    void applyReleaseStage(Project project, String stage) {
        final String releaseStage = 'release.stage'
        project.allprojects.each { it.ext.set(releaseStage, stage) }
    }

    void configurePublishingIfPresent(Project project) {
        project.plugins.withType(MavenPublishPlugin) {
            def tasks = project.tasks.withType(GenerateMavenPom)
            project.rootProject.tasks.named('postRelease').configure {
                it.dependsOn(tasks)
            }
        }

        project.plugins.withType(IvyPublishPlugin) {
            TaskCollection tasks = project.tasks.withType(GenerateIvyDescriptor)
            project.rootProject.tasks.named('postRelease').configure {
                it.dependsOn(tasks)
            }
        }
    }

    @CompileDynamic
    void configureArtifactoryGradlePluginIfPresent(Project project) {
        project.plugins.withId('com.jfrog.artifactory') {
            logger.info('Configuring jfrog artifactory plugin to work with release plugin')
            Class taskClass = null
            if (isClassPresent('org.jfrog.gradle.plugin.artifactory.task.BuildInfoBaseTask')) {
                project.logger.warn 'Please upgrade com.jfrog.artifactory (org.jfrog.buildinfo:build-info-extractor-gradle:) to version 4.6.0 or above'
                taskClass = Class.forName('org.jfrog.gradle.plugin.artifactory.task.BuildInfoBaseTask')
            } else if (isClassPresent('org.jfrog.gradle.plugin.artifactory.task.ArtifactoryTask')) {
                // JFrog removed BuildInfoBaseTask see https://www.jfrog.com/jira/browse/GAP-281
                taskClass = Class.forName('org.jfrog.gradle.plugin.artifactory.task.ArtifactoryTask')
            }
            if (taskClass != null) {
                TaskCollection artifactoryTasks = project.tasks.withType(taskClass)
                artifactoryTasks.configureEach { Task task ->
                    project.plugins.withType(JavaPlugin) {
                        task.dependsOn(project.tasks.named('build'))
                    }
                }
                project.rootProject.tasks.named('postRelease').configure {
                    it.dependsOn(artifactoryTasks)
                }
            }
        }
    }

    boolean isClassPresent(String name) {
        try {
            Class.forName(name)
            return true
        } catch (Throwable ex) {
            logger.debug("Class $name is not present")
            return false
        }
    }

    void checkForBadBranchNames() {
        checkBranchName(gitBuildService.get().currentBranch)
    }

    @PackageScope
    static void checkBranchName(String currentBranch) {
        if (!currentBranch) {
            return
        }
        if (currentBranch.endsWith('-')) {
            throw new GradleException('Nebula Release plugin does not support branches that end with dash (-).' +
                    'Please rename your branch')
        }
        if (currentBranch.contains('--')) {
            throw new GradleException("Branch ${currentBranch} is invalid. Nebula Release plugin does not support branches that contain double dash (-) as it leads to bad build metadata for SemVer." +
                    " Please rename your branch")
        }
        if (currentBranch ==~ /release\/\d+(\.\d+)?/) {
            throw new GradleException('Branches with pattern release/<version> are used to calculate versions. The version must be of form: <major>.x, <major>.<minor>.x, or <major>.<minor>.<patch>')
        }
    }
}
