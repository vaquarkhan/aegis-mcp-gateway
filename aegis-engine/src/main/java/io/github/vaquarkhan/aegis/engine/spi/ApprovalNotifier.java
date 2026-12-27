/*
 * Copyright 2026 Viquar Khan and the Aegis MCP Gateway contributors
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
package io.github.vaquarkhan.aegis.engine.spi;

import java.util.Map;

/**
 * Told when an approval request opens and when it is decided, so that something outside the gateway
 * (a portal, a mail or chat bridge) can tell the people who approve.
 *
 * <p>A notifier is an observer. It cannot change a decision, and a notifier that fails or blocks
 * must never change the outcome of a tool call or of an approver's decision: implementations hand
 * the event off and return at once. The event carries what identifies the request (id, source,
 * tool, class, resources, requester, expiry, the request id of the originating call) and, when
 * configured, deep links into the reference console that name only that request id. It never
 * carries the arguments, the preview, the approval token or the dry-run receipt. A receiver that
 * needs those reads them from the admin API as the approver.
 */
@FunctionalInterface
public interface ApprovalNotifier {

  /** Event name for a request that was just opened. */
  String REQUESTED = "APPROVAL_REQUESTED";

  /** Event name for a request that was approved or declined. */
  String DECIDED = "APPROVAL_DECIDED";

  /**
   * @param event a flat JSON object; {@code event} is {@link #REQUESTED} or {@link #DECIDED}
   */
  void notify(Map<String, Object> event);
}
