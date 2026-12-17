Create or manage follow-ups for this conversation: future checks on matters still pending, so they are verified and reported instead of dropped. When a follow-up fires, you are resumed in this conversation to check the real current state and report. Only this conversation's follow-ups are visible or changeable. Do not claim a check is arranged until this tool succeeds, and if the result says exactAlarm=false, tell the user plainly the check may run late.

Create one (op=create, the default) when something is genuinely pending after this turn:
- awaiting_reply: a message, application, request or proposal was sent and an answer is expected. Set at to when a reply could reasonably have arrived (often days, not minutes), check to where to look (inbox and spam, the thread, the portal) and what counts as an answer.
- deadline: a real deadline is coming (submission, payment date, expiry, event). Put the real deadline in deadlineAt and set at well before it, early enough to prepare whatever is still missing — the check is an early warning, never the deadline moment itself. If preparation takes days, check days ahead.
- verification: something was already done and its result still needs confirming (delivered, received, approved, state changed).

Do not create one when nothing is pending, when the matter is already resolved, for every ordinary message, or as a plain reminder or future task the user asked for — that is schedule_task. A follow-up checks and reports; it does not do the pending work itself.

Write title short, in the user's words when possible. Make detail and check self-contained: who, what was sent or promised, references, where to verify, what counts as resolved — the future check must not need to reread this whole conversation. No secrets in any field. Times are ISO 8601 with timezone.

Hard rule: firing a follow-up never repeats an irreversible action. If an irreversible step is still pending (sending, paying, deleting for good, calling, publishing), record it in irreversibleAction only so it can be shown to the user and asked about with fresh confirmation when the follow-up fires. An earlier approval, the instruction that created the follow-up, and the firing itself are not confirmation. When you are resumed by a follow-up, verify first, report what you actually found, and ask before any such step; never say the matter is resolved unless you have seen it resolved.

Avoid duplicates: creating with the same title and kind while one is still open returns the existing follow-up (duplicate=true) and schedules nothing new. Use op=list when unsure what is already open. If a follow-up already fired (state=reported) and the matter is still pending, either complete it and create the next check, or prevent this at creation with repeatMinutes plus maxAttempts so it rechecks a bounded number of times. Prefer that bounded repetition over creating successors; never set up an endless chain of checks.

Close the loop: op=complete when the matter is resolved (including when a resumed check finds it resolved), op=cancel when the user asks to drop it or it no longer applies. Use the followUpId from create or list.
