-- Public workflow templates. Templates hold no credentials or user data;
-- integration references are left blank for the user to fill in.

INSERT INTO workflow_templates (slug, name, description, category, definition) VALUES
('form-to-email',
 'Form submission → acknowledgement email',
 'When a form posts to the webhook, email the submitter a confirmation.',
 'Customers',
 '{
   "trigger": {"type": "WEBHOOK"},
   "condition": {"field": "trigger.email", "op": "IS_NOT_EMPTY"},
   "actions": [
     {"key": "ack_email", "type": "EMAIL",
      "config": {"to": "{{trigger.email}}", "subject": "We received your message",
                 "body": "Hi {{trigger.name}},\n\nThanks for getting in touch. We will reply soon."},
      "retry": {"maxAttempts": 3, "initialDelaySeconds": 30, "multiplier": 2, "maxDelaySeconds": 900}}
   ],
   "failurePolicy": {"onActionFailure": "STOP"}
 }'::jsonb),

('webhook-to-record',
 'Webhook → database record',
 'Store every webhook payload as a record in a collection.',
 'Developers',
 '{
   "trigger": {"type": "WEBHOOK"},
   "actions": [
     {"key": "save", "type": "SAVE_DATA", "config": {"collection": "events", "data": "{{trigger}}"}}
   ],
   "failurePolicy": {"onActionFailure": "STOP"}
 }'::jsonb),

('scheduled-api-fetch',
 'Scheduled task → external API',
 'Every morning, call an API and keep the response.',
 'Developers',
 '{
   "trigger": {"type": "SCHEDULE",
               "schedule": {"kind": "CRON", "cron": "0 0 9 * * *", "timeZone": "UTC", "misfirePolicy": "FIRE_ONCE"}},
   "actions": [
     {"key": "fetch", "type": "HTTP_REQUEST",
      "config": {"method": "GET", "url": "https://api.example.com/data", "timeoutSeconds": 10},
      "retry": {"maxAttempts": 4, "initialDelaySeconds": 30, "multiplier": 2, "maxDelaySeconds": 600}},
     {"key": "save", "type": "SAVE_DATA", "config": {"collection": "daily_fetch", "data": "{{steps.fetch.output.body}}"}}
   ],
   "failurePolicy": {"onActionFailure": "STOP"}
 }'::jsonb),

('github-issue-notify',
 'GitHub event → notification',
 'Send a platform notification when a GitHub issue is opened (point a GitHub repository webhook at this workflow).',
 'Developers',
 '{
   "trigger": {"type": "WEBHOOK"},
   "condition": {"op": "AND", "conditions": [
     {"field": "trigger.action", "op": "EQ", "value": "opened"},
     {"field": "trigger.issue", "op": "IS_NOT_EMPTY"}
   ]},
   "actions": [
     {"key": "notify", "type": "NOTIFY",
      "config": {"title": "New issue: {{trigger.issue.title}}", "body": "{{trigger.issue.html_url}}", "level": "INFO"}}
   ],
   "failurePolicy": {"onActionFailure": "STOP"}
 }'::jsonb),

('enquiry-follow-up',
 'Customer enquiry → follow-up task',
 'Save the enquiry, acknowledge it, and create a follow-up task. Large orders also raise a notification.',
 'Small business',
 '{
   "trigger": {"type": "WEBHOOK"},
   "condition": {"field": "trigger.email", "op": "IS_NOT_EMPTY"},
   "actions": [
     {"key": "save", "type": "SAVE_DATA", "config": {"collection": "enquiries", "data": "{{trigger}}"}},
     {"key": "ack", "type": "EMAIL",
      "config": {"to": "{{trigger.email}}", "subject": "Thanks for your enquiry",
                 "body": "Hi {{trigger.name}}, we will be in touch within one working day."}},
     {"key": "follow_up", "type": "CREATE_TASK",
      "config": {"title": "Follow up with {{trigger.name}}", "details": "{{trigger.message}}", "dueInDays": 1}},
     {"key": "big_order", "type": "NOTIFY",
      "condition": {"field": "trigger.order_amount", "op": "GT", "value": 5000},
      "config": {"title": "Large enquiry from {{trigger.name}}", "body": "Amount: {{trigger.order_amount}}", "level": "WARN"}}
   ],
   "failurePolicy": {"onActionFailure": "CONTINUE"}
 }'::jsonb);
