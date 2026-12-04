package io.jenkins.plugins.oras.parameter;

import hudson.model.ParameterDefinition;
import hudson.model.Run;
import java.util.List;
import java.util.concurrent.TimeoutException;
import org.jenkinsci.plugins.workflow.support.steps.input.InputAction;
import org.jenkinsci.plugins.workflow.support.steps.input.InputStepExecution;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Find parameter definitions declared on Pipeline input steps.
 * Must only be loaded when the optional pipeline-input-step plugin is active.
 */
final class InputStepParameters {

    /**
     * Logger
     */
    private static final Logger LOG = LoggerFactory.getLogger(InputStepParameters.class);

    /**
     * Private constructor to prevent instantiation of the utility class.
     */
    private InputStepParameters() {
        // Private constructor to prevent instantiation
    }

    /**
     * Check if the given parameter definition is declared on a pending input step of the run
     * @param run The run
     * @param definition The parameter definition
     * @return True if the definition is declared on a pending input step of the run
     */
    static boolean isDeclaredOn(Run<?, ?> run, ParameterDefinition definition) {
        InputAction action = run.getAction(InputAction.class);
        if (action == null) {
            return false;
        }
        try {
            for (InputStepExecution execution : action.getExecutions()) {
                List<ParameterDefinition> parameters = execution.getInput().getParameters();
                // Identity check on purpose. Same as for job parameters
                if (parameters != null && parameters.stream().anyMatch(parameter -> parameter == definition)) {
                    return true;
                }
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            LOG.warn("Interrupted while loading input steps of {}", run.getExternalizableId(), e);
        } catch (TimeoutException e) {
            LOG.warn("Timeout while loading input steps of {}", run.getExternalizableId(), e);
        }
        return false;
    }
}
