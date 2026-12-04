package io.jenkins.plugins.oras.parameter;

import static com.github.tomakehurst.wiremock.client.WireMock.anyRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.anyUrl;
import static com.github.tomakehurst.wiremock.client.WireMock.equalTo;
import static com.github.tomakehurst.wiremock.client.WireMock.matching;
import static com.github.tomakehurst.wiremock.client.WireMock.moreThanOrExactly;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;

import com.cloudbees.plugins.credentials.CredentialsProvider;
import com.cloudbees.plugins.credentials.CredentialsScope;
import com.cloudbees.plugins.credentials.domains.Domain;
import com.cloudbees.plugins.credentials.impl.UsernamePasswordCredentialsImpl;
import com.github.tomakehurst.wiremock.client.WireMock;
import com.github.tomakehurst.wiremock.junit5.WireMockRuntimeInfo;
import com.github.tomakehurst.wiremock.junit5.WireMockTest;
import hudson.model.FreeStyleProject;
import hudson.model.Item;
import hudson.model.ParametersDefinitionProperty;
import hudson.model.User;
import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.function.Consumer;
import jenkins.model.Jenkins;
import jenkins.security.QueueItemAuthenticatorConfiguration;
import land.oras.auth.NoAuthProvider;
import org.htmlunit.HttpMethod;
import org.htmlunit.WebRequest;
import org.htmlunit.WebResponse;
import org.jenkinsci.plugins.workflow.cps.CpsFlowDefinition;
import org.jenkinsci.plugins.workflow.cps.CpsFlowExecution;
import org.jenkinsci.plugins.workflow.job.WorkflowJob;
import org.jenkinsci.plugins.workflow.job.WorkflowRun;
import org.jenkinsci.plugins.workflow.support.steps.input.InputAction;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.jvnet.hudson.test.JenkinsRule;
import org.jvnet.hudson.test.MockAuthorizationStrategy;
import org.jvnet.hudson.test.MockQueueItemAuthenticator;
import org.jvnet.hudson.test.junit.jupiter.WithJenkins;

/**
 * Ensure credentials are resolved in the context of the job owning the parameter and never in the Jenkins root
 * context where {@link CredentialsScope#SYSTEM} credentials are visible.
 */
@WithJenkins
@WireMockTest
class CredentialsScopeTest {

    private static final String SYSTEM_CREDENTIALS_ID = "system-credentials";
    private static final String GLOBAL_CREDENTIALS_ID = "global-credentials";
    private static final String CONFIGURE_USER = "configure";
    private static final String BUILD_USER = "build";
    private static final String RUN_AS_USER = "run-as";
    private static final String RUN_AS_USER_WITHOUT_USE_ITEM = "run-as-without-use-item";

    private JenkinsRule rule;
    private WireMock wireMock;
    private String registry;
    private FreeStyleProject job;

    /**
     * The different parameter definitions sharing the credentials resolution
     */
    enum Kind {
        TAG {
            @Override
            AbstractOrasParameterDefinition create(String registry) {
                OrasTagParameterDefinition definition =
                        new OrasTagParameterDefinition("ORAS_PARAM", "Tag", registry + "/poc/repo");
                definition.setInsecure(true);
                return definition;
            }

            @Override
            void fetch(AbstractOrasParameterDefinition definition) {
                ((OrasTagParameterDefinition) definition).getTags();
            }
        },
        REPOSITORY {
            @Override
            AbstractOrasParameterDefinition create(String registry) {
                OrasRepositoryParameterDefinition definition =
                        new OrasRepositoryParameterDefinition("ORAS_PARAM", "Repository", registry);
                definition.setInsecure(true);
                return definition;
            }

            @Override
            void fetch(AbstractOrasParameterDefinition definition) {
                ((OrasRepositoryParameterDefinition) definition).getRepositories();
            }
        },
        PLATFORM {
            @Override
            AbstractOrasParameterDefinition create(String registry) {
                OrasPlatformParameterDefinition definition =
                        new OrasPlatformParameterDefinition("ORAS_PARAM", "Platform", registry + "/poc/repo:latest");
                definition.setInsecure(true);
                return definition;
            }

            @Override
            void fetch(AbstractOrasParameterDefinition definition) {
                ((OrasPlatformParameterDefinition) definition).getPlatforms();
            }
        };

        abstract AbstractOrasParameterDefinition create(String registry);

        abstract void fetch(AbstractOrasParameterDefinition definition);
    }

    @BeforeEach
    void setUp(JenkinsRule rule, WireMockRuntimeInfo wmRuntimeInfo) throws Exception {
        this.rule = rule;
        this.wireMock = wmRuntimeInfo.getWireMock();
        this.registry = URI.create(wmRuntimeInfo.getHttpBaseUrl()).getAuthority();
        wireMock.register(WireMock.any(WireMock.urlPathMatching("/v2/.*"))
                .withHeader("Authorization", WireMock.absent())
                .atPriority(1)
                .willReturn(WireMock.aResponse()
                        .withStatus(401)
                        .withHeader("WWW-Authenticate", "Basic realm=\"registry\"")));
        wireMock.register(
                WireMock.get(WireMock.urlPathMatching("/v2/.*/tags/list")).willReturn(WireMock.okJson("""
                        {"name":"poc/repo","tags":["v1.0.0"]}
                        """)));
        wireMock.register(WireMock.get(WireMock.urlPathEqualTo("/v2/_catalog")).willReturn(WireMock.okJson("""
                        {"repositories":["poc/repo"]}
                        """)));

        CredentialsProvider.lookupStores(rule.jenkins)
                .iterator()
                .next()
                .addCredentials(
                        Domain.global(),
                        new UsernamePasswordCredentialsImpl(
                                CredentialsScope.SYSTEM,
                                SYSTEM_CREDENTIALS_ID,
                                "System credentials",
                                "system-user",
                                "system-password-123456"));
        CredentialsProvider.lookupStores(rule.jenkins)
                .iterator()
                .next()
                .addCredentials(
                        Domain.global(),
                        new UsernamePasswordCredentialsImpl(
                                CredentialsScope.GLOBAL,
                                GLOBAL_CREDENTIALS_ID,
                                "Global credentials",
                                "global-user",
                                "global-password-123456"));

        job = rule.createFreeStyleProject("oras-poc");
        rule.jenkins.setSecurityRealm(rule.createDummySecurityRealm());
        rule.jenkins.setAuthorizationStrategy(new MockAuthorizationStrategy()
                .grant(Jenkins.ADMINISTER)
                .everywhere()
                .to("admin")
                .grant(Jenkins.READ)
                .everywhere()
                .to(CONFIGURE_USER, BUILD_USER)
                .grant(Item.READ, Item.CONFIGURE)
                .onItems(job)
                .to(CONFIGURE_USER)
                .grant(Item.READ, Item.BUILD)
                .onItems(job)
                .to(BUILD_USER)
                .grant(Item.READ, CredentialsProvider.USE_ITEM)
                .onItems(job)
                .to(RUN_AS_USER)
                .grant(Item.READ)
                .onItems(job)
                .to(RUN_AS_USER_WITHOUT_USE_ITEM));
    }

    @ParameterizedTest
    @EnumSource(Kind.class)
    void testConnectionDoesNotSendSystemCredentials(Kind kind) throws Exception {
        testConnection(kind, SYSTEM_CREDENTIALS_ID);
        assertNoCredentialsSent();
    }

    @ParameterizedTest
    @EnumSource(Kind.class)
    void testConnectionSendsGlobalCredentials(Kind kind) throws Exception {
        testConnection(kind, GLOBAL_CREDENTIALS_ID);
        assertCredentialsSent("global-user", "global-password-123456");
    }

    @Test
    void testConnectionRequiresConfigurePermission() throws Exception {
        try (JenkinsRule.WebClient wc = rule.createWebClient().login(BUILD_USER)) {
            wc.setThrowExceptionOnFailingStatusCode(false);
            WebResponse response = wc.getPage(testConnectionRequest(wc, Kind.TAG, GLOBAL_CREDENTIALS_ID))
                    .getWebResponse();
            assertEquals(403, response.getStatusCode());
        }
        wireMock.verifyThat(0, anyRequestedFor(anyUrl()));
    }

    @ParameterizedTest
    @EnumSource(Kind.class)
    void buildFormDoesNotSendSystemCredentials(Kind kind) throws Exception {
        renderBuildForm(kind, SYSTEM_CREDENTIALS_ID);
        assertNoCredentialsSent();
    }

    @ParameterizedTest
    @EnumSource(Kind.class)
    void buildFormSendsGlobalCredentials(Kind kind) throws Exception {
        renderBuildForm(kind, GLOBAL_CREDENTIALS_ID);
        assertCredentialsSent("global-user", "global-password-123456");
    }

    @ParameterizedTest
    @EnumSource(Kind.class)
    void lookupOutsideRequestDoesNotSendSystemCredentials(Kind kind) throws Exception {
        fetchOutsideRequest(kind, SYSTEM_CREDENTIALS_ID, definition -> addParameter(job, definition));
        assertNoCredentialsSent();
    }

    @ParameterizedTest
    @EnumSource(Kind.class)
    void lookupOutsideRequestSendsGlobalCredentials(Kind kind) throws Exception {
        fetchOutsideRequest(kind, GLOBAL_CREDENTIALS_ID, definition -> addParameter(job, definition));
        assertCredentialsSent("global-user", "global-password-123456");
    }

    @ParameterizedTest
    @EnumSource(Kind.class)
    void lookupWithoutOwningJobDoesNotSendCredentials(Kind kind) throws Exception {
        fetchOutsideRequest(kind, GLOBAL_CREDENTIALS_ID, definition -> {});
        assertNoCredentialsSent();
    }

    @ParameterizedTest
    @EnumSource(Kind.class)
    void jobRunningAsUserDoesNotSendSystemCredentials(Kind kind) throws Exception {
        runJobAs(RUN_AS_USER);
        fetchOutsideRequest(kind, SYSTEM_CREDENTIALS_ID, definition -> addParameter(job, definition));
        assertNoCredentialsSent();
    }

    @ParameterizedTest
    @EnumSource(Kind.class)
    void jobRunningAsUserAllowedToUseItemSendsGlobalCredentials(Kind kind) throws Exception {
        runJobAs(RUN_AS_USER);
        fetchOutsideRequest(kind, GLOBAL_CREDENTIALS_ID, definition -> addParameter(job, definition));
        assertCredentialsSent("global-user", "global-password-123456");
    }

    @ParameterizedTest
    @EnumSource(Kind.class)
    void jobRunningAsUserNotAllowedToUseItemDoesNotSendGlobalCredentials(Kind kind) throws Exception {
        runJobAs(RUN_AS_USER_WITHOUT_USE_ITEM);
        fetchOutsideRequest(kind, GLOBAL_CREDENTIALS_ID, definition -> addParameter(job, definition));
        assertNoCredentialsSent();
    }

    @Test
    void inputStepDoesNotSendSystemCredentials() throws Exception {
        renderInputStep(SYSTEM_CREDENTIALS_ID);
        assertNoCredentialsSent();
    }

    @Test
    void inputStepSendsGlobalCredentials() throws Exception {
        renderInputStep(GLOBAL_CREDENTIALS_ID);
        assertCredentialsSent("global-user", "global-password-123456");
    }

    @Test
    void controllerAuthStoreIsNeverUsed() {
        assertInstanceOf(NoAuthProvider.class, RegistryClient.authProvider(null));
    }

    private void runJobAs(String user) {
        QueueItemAuthenticatorConfiguration.get()
                .getAuthenticators()
                .add(new MockQueueItemAuthenticator()
                        .authenticate(
                                job.getFullName(), User.getById(user, true).impersonate2()));
    }

    private void renderInputStep(String credentialsId) throws Exception {
        WorkflowJob pipeline = rule.createProject(WorkflowJob.class, "input-poc");
        pipeline.setDefinition(new CpsFlowDefinition("""
                input message: 'Select tag', parameters: [
                    orasTagParameter(name: 'ORAS_PARAM', description: 'Tag', containerRef: '%s/poc/repo', credentialsId: '%s', insecure: true)
                ]
                """.formatted(registry, credentialsId), true));
        WorkflowRun run = pipeline.scheduleBuild2(0).waitForStart();
        CpsFlowExecution execution =
                (CpsFlowExecution) run.getExecutionPromise().get();
        // Executions of InputAction are cached on first access, so wait for the action before reading them
        while (run.getAction(InputAction.class) == null && run.isBuilding()) {
            execution.waitForSuspension();
        }
        InputAction action = run.getAction(InputAction.class);
        assertNotNull(action, "Build did not reach the input step");
        assertEquals(1, action.getExecutions().size());
        // Parameters are not attached to any job
        wireMock.resetRequests();
        try (JenkinsRule.WebClient wc = rule.createWebClient().login("admin")) {
            wc.goTo(run.getUrl() + "input/");
        }
        run.doStop();
        rule.waitForCompletion(run);
    }

    private void testConnection(Kind kind, String credentialsId) throws Exception {
        try (JenkinsRule.WebClient wc = rule.createWebClient().login(CONFIGURE_USER)) {
            WebResponse response =
                    wc.getPage(testConnectionRequest(wc, kind, credentialsId)).getWebResponse();
            assertEquals(200, response.getStatusCode());
        }
    }

    private WebRequest testConnectionRequest(JenkinsRule.WebClient wc, Kind kind, String credentialsId)
            throws Exception {
        AbstractOrasParameterDefinition definition = kind.create(registry);
        WebRequest request = new WebRequest(
                wc.createCrumbedUrl("job/" + job.getName() + "/descriptorByName/"
                        + definition.getClass().getName() + "/testConnection"),
                HttpMethod.POST);
        request.setRequestBody(
                "containerRef=" + definition.getContainerRef() + "&credentialsId=" + credentialsId + "&insecure=true");
        request.setAdditionalHeader("Content-Type", "application/x-www-form-urlencoded");
        return request;
    }

    private void renderBuildForm(Kind kind, String credentialsId) throws Exception {
        AbstractOrasParameterDefinition definition = kind.create(registry);
        definition.setCredentialsId(credentialsId);
        addParameter(job, definition);
        try (JenkinsRule.WebClient wc = rule.createWebClient().login(BUILD_USER)) {
            // Jenkins renders the parameters form with a 405 status on GET
            wc.setThrowExceptionOnFailingStatusCode(false);
            assertEquals(
                    405,
                    wc.goTo("job/" + job.getName() + "/build?delay=0sec")
                            .getWebResponse()
                            .getStatusCode());
        }
    }

    private void fetchOutsideRequest(Kind kind, String credentialsId, Consumer<AbstractOrasParameterDefinition> setup) {
        AbstractOrasParameterDefinition definition = kind.create(registry);
        definition.setCredentialsId(credentialsId);
        setup.accept(definition);
        kind.fetch(definition);
    }

    private static void addParameter(FreeStyleProject job, AbstractOrasParameterDefinition definition) {
        try {
            job.removeProperty(ParametersDefinitionProperty.class);
            job.addProperty(new ParametersDefinitionProperty(definition));
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    private void assertNoCredentialsSent() {
        wireMock.verifyThat(moreThanOrExactly(1), anyRequestedFor(anyUrl()));
        wireMock.verifyThat(0, anyRequestedFor(anyUrl()).withHeader("Authorization", matching(".*")));
    }

    private void assertCredentialsSent(String username, String password) {
        String expected = "Basic "
                + Base64.getEncoder().encodeToString((username + ":" + password).getBytes(StandardCharsets.UTF_8));
        wireMock.verifyThat(
                moreThanOrExactly(1), anyRequestedFor(anyUrl()).withHeader("Authorization", equalTo(expected)));
    }
}
