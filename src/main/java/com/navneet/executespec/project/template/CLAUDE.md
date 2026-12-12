# Project template access

Project template listing uses `ProjectAccessGuard.assertCanRead`; creation and deletion use
`assertCanWrite` with the full authenticated principal. This preserves explicit external project
collaborator access and rejects viewers for mutations. Deletion also checks that the template's
owner matches the project in the URL; organization templates must match both that project's
organization and the caller's organization. Endpoint paths and request/response shapes are unchanged.
