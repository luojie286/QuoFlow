package com.quote.workflow.temporal;

import com.quote.workflow.temporal.WorkflowDtos.ReviewCommand;
import com.quote.workflow.temporal.WorkflowDtos.ReviewUpdateResult;
import com.quote.workflow.temporal.WorkflowDtos.WorkflowInput;
import com.quote.workflow.temporal.WorkflowDtos.WorkflowResult;
import com.quote.workflow.temporal.WorkflowDtos.WorkflowStateSnapshot;
import io.temporal.workflow.QueryMethod;
import io.temporal.workflow.UpdateMethod;
import io.temporal.workflow.UpdateValidatorMethod;
import io.temporal.workflow.WorkflowInterface;
import io.temporal.workflow.WorkflowMethod;

@WorkflowInterface
public interface QuoteIngestionWorkflow {

    @WorkflowMethod
    WorkflowResult processQuote(WorkflowInput input);

    @UpdateMethod
    ReviewUpdateResult submitReview(ReviewCommand command);

    @UpdateValidatorMethod(updateName = "submitReview")
    void validateSubmitReview(ReviewCommand command);

    @QueryMethod
    WorkflowStateSnapshot getState();
}
