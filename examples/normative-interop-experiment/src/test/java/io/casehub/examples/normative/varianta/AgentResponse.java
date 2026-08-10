/*
 * Copyright 2026-Present The Case Hub Authors
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package io.casehub.examples.normative.varianta;

import java.util.Map;

public record AgentResponse(
    String action, String reason, String statusUpdate, Map<String, Object> toolResult) {

  public static final String ACKNOWLEDGE = "acknowledge";
  public static final String REPORT_STATUS = "report_status";
  public static final String REPORT_FAILURE = "report_failure";
  public static final String REPORT_DECLINE = "report_decline";
  public static final String REPORT_COMPLETION = "report_completion";
  public static final String QUERY_AGENTS = "query_agents";
  public static final String RESPOND_TO_QUERY = "respond_to_query";
  public static final String CALL_TOOL = "call_tool";
}
