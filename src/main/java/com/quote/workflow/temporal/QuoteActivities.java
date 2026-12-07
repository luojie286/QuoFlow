package com.quote.workflow.temporal;

import com.quote.workflow.temporal.WorkflowDtos.ExtractQuoteInput;
import com.quote.workflow.temporal.WorkflowDtos.ExtractQuoteResult;
import com.quote.workflow.temporal.WorkflowDtos.IngestQuoteInput;
import com.quote.workflow.temporal.WorkflowDtos.IngestQuoteResult;
import com.quote.workflow.temporal.WorkflowDtos.MarkTerminalStatusInput;
import com.quote.workflow.temporal.WorkflowDtos.ParsePdfInput;
import com.quote.workflow.temporal.WorkflowDtos.ParsePdfResult;
import com.quote.workflow.temporal.WorkflowDtos.RecordReviewInput;
import com.quote.workflow.temporal.WorkflowDtos.RecordReviewResult;
import com.quote.workflow.temporal.WorkflowDtos.SyncReviewStateResult;
import com.quote.workflow.temporal.WorkflowDtos.ValidateQuoteInput;
import com.quote.workflow.temporal.WorkflowDtos.ValidateQuoteResult;
import io.temporal.activity.ActivityInterface;
import io.temporal.activity.ActivityMethod;

@ActivityInterface
public interface QuoteActivities {

    @ActivityMethod
    ParsePdfResult parsePdf(ParsePdfInput input);

    @ActivityMethod
    ExtractQuoteResult extractQuote(ExtractQuoteInput input);

    @ActivityMethod
    ValidateQuoteResult validateQuote(ValidateQuoteInput input);

    @ActivityMethod
    RecordReviewResult recordReview(RecordReviewInput input);

    @ActivityMethod
    IngestQuoteResult ingestQuote(IngestQuoteInput input);

    @ActivityMethod
    void markTerminalStatus(MarkTerminalStatusInput input);

    @ActivityMethod
    SyncReviewStateResult syncReviewState(String jobId);
}
