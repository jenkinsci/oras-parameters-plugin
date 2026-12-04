package io.jenkins.plugins.oras.parameter;

import com.cloudbees.plugins.credentials.CredentialsProvider;
import com.cloudbees.plugins.credentials.common.StandardUsernamePasswordCredentials;
import com.cloudbees.plugins.credentials.common.UsernamePasswordCredentials;
import edu.umd.cs.findbugs.annotations.Nullable;
import hudson.PluginWrapper;
import hudson.model.Item;
import hudson.model.Job;
import hudson.model.ParameterDefinition;
import hudson.model.ParametersDefinitionProperty;
import hudson.model.Queue;
import hudson.model.Run;
import hudson.security.ACL;
import hudson.security.ACLContext;
import java.util.Collections;
import java.util.Map;
import jenkins.model.Jenkins;
import jenkins.security.QueueItemAuthenticator;
import jenkins.security.QueueItemAuthenticatorConfiguration;
import land.oras.ContainerRef;
import org.jspecify.annotations.NonNull;
import org.kohsuke.stapler.DataBoundSetter;
import org.kohsuke.stapler.Stapler;
import org.kohsuke.stapler.StaplerRequest2;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.security.core.Authentication;

/**
 * Base class for ORAS parameter definition
 */
public abstract class AbstractOrasParameterDefinition extends ParameterDefinition {

    /**
     * Logger
     */
    private static final Logger LOG = LoggerFactory.getLogger(AbstractOrasParameterDefinition.class);

    protected final String containerRef;
    protected String credentialsId;
    protected boolean insecure;

    /**
     * The job owning this parameter definition. Lazily resolved
     */
    private transient volatile Job<?, ?> owner;

    protected AbstractOrasParameterDefinition(@NonNull String name, String description, String containerRef) {
        super(name);
        setDescription(description);
        this.containerRef = containerRef;
    }

    public String getCredentialsId() {
        return credentialsId;
    }

    public abstract String getEffectiveDefaultTag();

    @DataBoundSetter
    public void setCredentialsId(String credentialsId) {
        this.credentialsId = credentialsId;
    }

    public String getContainerRef() {
        return containerRef;
    }

    public boolean isInsecure() {
        return insecure;
    }

    @DataBoundSetter
    public void setInsecure(boolean insecure) {
        this.insecure = insecure;
    }

    protected ContainerRef getEffectiveReference() {
        UsernamePasswordCredentials credentials = resolveCredentials();
        RegistryClient client = new RegistryClient(credentials, insecure);
        ContainerRef ref = ContainerRef.parse(containerRef);
        return client.getEffectiveReference(ref);
    }

    /**
     * Get a digest from a ref and cache it if needed
     * @param effectiveRef The ref
     * @param tag The tag to resolve
     * @return The digest
     */
    protected @Nullable String getDigest(ContainerRef effectiveRef, String tag) {
        String digest = OrasParameterCache.getDigest(effectiveRef.withTag(tag).toString());
        if (digest != null) {
            return digest;
        }
        UsernamePasswordCredentials credentials = resolveCredentials();
        RegistryClient client = new RegistryClient(credentials, insecure);
        digest = client.getDigest(effectiveRef.withTag(tag));
        // In case of invalid default tag
        if (digest != null) {
            OrasParameterCache.putDigest(effectiveRef.withTag(tag).toString(), digest);
        }
        return digest;
    }

    protected Map<String, String> getAnnotationsFromTag(ContainerRef effectiveRef, String tag) {
        return getAnnotations(effectiveRef.withTag(tag));
    }

    protected Map<String, String> getAnnotationsFromDigest(ContainerRef effectiveRef, String digest) {
        return getAnnotations(effectiveRef.withDigest(digest));
    }

    private Map<String, String> getAnnotations(ContainerRef effectiveRef) {
        Map<String, String> annotations = OrasParameterCache.getAnnotations(effectiveRef.toString());
        if (annotations != null) {
            return annotations;
        }
        UsernamePasswordCredentials credentials = resolveCredentials();
        RegistryClient client = new RegistryClient(credentials, insecure);
        annotations = client.getAnnotations(effectiveRef);
        OrasParameterCache.putAnnotations(effectiveRef.toString(), annotations);
        return annotations;
    }

    /**
     * Resolve the credentials of this parameter in the context of the job owning it
     * @return The credentials or null if not set, not found or not available to the owning job
     */
    protected @Nullable StandardUsernamePasswordCredentials resolveCredentials() {
        if (credentialsId == null || credentialsId.trim().isEmpty()) {
            return null;
        }
        Job<?, ?> job = findOwner();
        if (job == null) {
            LOG.warn("Unable to find the job owning parameter {}. Ignoring credentials {}", getName(), credentialsId);
            return null;
        }
        return resolveCredentials(job, credentialsId);
    }

    /**
     * Resolve credentials in the context of the given item.
     * Never resolve against the Jenkins root context to avoid exposing SYSTEM scoped credentials
     * @param item The item in which context to resolve credentials
     * @param credentialsId The credentials ID
     * @return The credentials or null if not set, not found or not available to the item
     */
    protected static @Nullable StandardUsernamePasswordCredentials resolveCredentials(
            @Nullable Item item, @Nullable String credentialsId) {
        if (item == null || credentialsId == null || credentialsId.trim().isEmpty()) {
            return null;
        }
        Authentication authentication = item instanceof Queue.Task task ? authenticationOf(task) : ACL.SYSTEM2;
        StandardUsernamePasswordCredentials credentials = CredentialsProvider.findCredentialByIdInItem(
                credentialsId,
                StandardUsernamePasswordCredentials.class,
                item,
                authentication,
                Collections.emptyList());
        // Same fallback as CredentialsProvider#findCredentialById when the job runs as a user allowed to use
        // credentials of the item. Lookup stays in the item context so SYSTEM scoped credentials remain excluded
        if (credentials == null
                && !ACL.SYSTEM2.equals(authentication)
                && item.hasPermission2(authentication, CredentialsProvider.USE_ITEM)) {
            credentials = CredentialsProvider.findCredentialByIdInItem(
                    credentialsId,
                    StandardUsernamePasswordCredentials.class,
                    item,
                    ACL.SYSTEM2,
                    Collections.emptyList());
        }
        if (credentials == null) {
            LOG.warn("Credentials {} not found or not available to {}", credentialsId, item.getFullName());
        }
        return credentials;
    }

    /**
     * Find the job owning this parameter definition.
     * Use the current request ancestor if available, otherwise search all jobs.
     * @return The owning job or null if not found
     */
    protected @Nullable Job<?, ?> findOwner() {
        Job<?, ?> cached = owner;
        if (cached != null && isOwnedBy(cached)) {
            return cached;
        }
        StaplerRequest2 req = Stapler.getCurrentRequest2();
        if (req != null) {
            Job<?, ?> job = req.findAncestorObject(Job.class);
            if (job != null && isOwnedBy(job)) {
                owner = job;
                return job;
            }
            // Parameters of a Pipeline input step are not attached to the job but to the waiting run
            Run<?, ?> run = req.findAncestorObject(Run.class);
            if (run != null && isInputStepPluginActive() && InputStepParameters.isDeclaredOn(run, this)) {
                return run.getParent();
            }
        }
        try (ACLContext ignored = ACL.as2(ACL.SYSTEM2)) {
            for (Job<?, ?> job : Jenkins.get().allItems(Job.class)) {
                if (isOwnedBy(job)) {
                    owner = job;
                    return job;
                }
            }
        }
        return null;
    }

    /**
     * The authentication a task runs as. Jobs without an explicit run-as user use the Jenkins default, which is
     * the system context for the credentials lookup. Only an explicitly configured user is restricted by ACL
     */
    private static Authentication authenticationOf(Queue.Task task) {
        for (QueueItemAuthenticator authenticator :
                QueueItemAuthenticatorConfiguration.get().getAuthenticators()) {
            Authentication configured = authenticator.authenticate2(task);
            if (configured != null) {
                return configured;
            }
        }
        return ACL.SYSTEM2;
    }

    private boolean isOwnedBy(@NonNull Job<?, ?> job) {
        ParametersDefinitionProperty property = job.getProperty(ParametersDefinitionProperty.class);
        // Identity check on purpose. Parameter definitions with same values can exist on different jobs
        return property != null
                && property.getParameterDefinitions().stream().anyMatch(definition -> definition == this);
    }

    private static boolean isInputStepPluginActive() {
        PluginWrapper plugin = Jenkins.get().getPluginManager().getPlugin("pipeline-input-step");
        return plugin != null && plugin.isActive();
    }
}
