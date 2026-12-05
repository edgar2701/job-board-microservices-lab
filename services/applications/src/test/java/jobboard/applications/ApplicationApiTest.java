package jobboard.applications;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.nio.charset.StandardCharsets;
import java.util.UUID;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;

/**
 * Endpoints and the fixed code table: 201/200 on success, 403 for a wrong role (before the body is read), 404 for a
 * non-participant or unknown id, 409 for conflicts, 400 for malformed input, 413 past the 64 KB cap.
 */
@AutoConfigureMockMvc
@Tag("integration")
class ApplicationApiTest extends DbTest {

    @Autowired
    MockMvc mvc;

    final UUID recruiter = UUID.randomUUID();
    final UUID candidate = UUID.randomUUID();
    final UUID otherCandidate = UUID.randomUUID();
    final UUID otherRecruiter = UUID.randomUUID();

    // ---- apply ------------------------------------------------------------------------------------------------------

    @Test
    void candidateAppliesToOpenJobAndGets201WithTheRecruiterCopiedFromTheJob() throws Exception {
        UUID job = seedJob(recruiter, "open");

        apply(candidate, "candidate", applyBody(job))
                .andExpect(status().isCreated())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
                .andExpect(jsonPath("$.job_id").value(job.toString()))
                .andExpect(jsonPath("$.candidate_id").value(candidate.toString()))
                .andExpect(jsonPath("$.recruiter_id").value(recruiter.toString()))
                .andExpect(jsonPath("$.status").value("submitted"))
                .andExpect(jsonPath("$.created_at").value(org.hamcrest.Matchers.endsWith("Z")))
                .andExpect(jsonPath("$.updated_at").value(org.hamcrest.Matchers.endsWith("Z")));
        assertThat(count("outbox")).isEqualTo(1);
    }

    @Test
    void recruiterCannotApplyIs403AndWritesNothing() throws Exception {
        UUID job = seedJob(recruiter, "open");

        apply(recruiter, "recruiter", applyBody(job))
                .andExpect(status().isForbidden())
                .andExpect(content().contentTypeCompatibleWith("application/problem+json"));
        assertThat(count("applications")).isZero();
        assertThat(count("outbox")).isZero();
    }

    @Test
    void unknownJobIs404ProblemJson() throws Exception {
        apply(candidate, "candidate", applyBody(UUID.randomUUID()))
                .andExpect(status().isNotFound())
                .andExpect(content().contentTypeCompatibleWith("application/problem+json"))
                .andExpect(jsonPath("$.detail").value("job not found"));
        assertThat(count("outbox")).isZero();
    }

    @Test
    void closedJobIs409() throws Exception {
        UUID job = seedJob(recruiter, "closed");

        apply(candidate, "candidate", applyBody(job))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.detail").value("job closed"));
        assertThat(count("applications")).isZero();
    }

    @Test
    void duplicateApplyIs409AndTheFirstStaysTheOnlyRow() throws Exception {
        UUID job = seedJob(recruiter, "open");
        apply(candidate, "candidate", applyBody(job)).andExpect(status().isCreated());

        apply(candidate, "candidate", applyBody(job))
                .andExpect(status().isConflict())
                .andExpect(content().contentTypeCompatibleWith("application/problem+json"));
        assertThat(applicationCount(job, candidate)).isEqualTo(1);
        assertThat(count("outbox")).isEqualTo(1);
    }

    @Test
    void malformedJobIdIs400() throws Exception {
        for (String bad : new String[] {
                "", "ABCDEF01-2345-6789-abcd-ef0123456789", "1-1-1-1-1", "not-a-uuid",
                " " + UUID.randomUUID() + " ", UUID.randomUUID().toString().replace("-", "")}) {
            apply(candidate, "candidate", "{\"job_id\":\"" + bad + "\"}").andExpect(status().isBadRequest());
        }
        assertThat(count("applications")).isZero();
        assertThat(count("outbox")).isZero();
    }

    @Test
    void hostileApplyBodiesAreRejectedNotServerErrors() throws Exception {
        UUID job = seedJob(recruiter, "open");
        String[] bodies = {
                "{\"job_id\":\"" + job + "\\u0000\"}",          // escaped NUL inside the id
                "{\"job_id\":\"" + job + "\u0000\"}",           // raw NUL byte
                "{\"job_id\":\"" + job + "\u0001\"}",           // raw control character
                "{\"job_id\":\"" + job + "\"} trailing",        // trailing garbage
                "{\"job_id\":\"" + job + "\"}}",
                "{\"job_id\":5}", "{\"job_id\":true}", "{\"job_id\":[\"" + job + "\"]}", "{\"job_id\":{}}",
                "{\"job_id\":null}", "{}", "", "[]", "{\"job_id\":"
        };
        for (String body : bodies) {
            apply(candidate, "candidate", body).andExpect(status().isBadRequest())
                    .andExpect(content().contentTypeCompatibleWith("application/problem+json"));
        }
        apply(candidate, "candidate", "{\"job_id\":\"" + job + "\"}", MediaType.TEXT_PLAIN)
                .andExpect(status().isUnsupportedMediaType());
        assertThat(count("applications")).isZero();
    }

    @Test
    void unknownFieldsAreIgnored() throws Exception {
        UUID job = seedJob(recruiter, "open");
        apply(candidate, "candidate", "{\"job_id\":\"" + job + "\",\"extra\":{\"deep\":[1,2]}}")
                .andExpect(status().isCreated());
    }

    @Test
    void exactly64KbBodyIsAcceptedAndOneByteMoreIs413() throws Exception {
        UUID job = seedJob(recruiter, "open");
        String prefix = "{\"job_id\":\"" + job + "\",\"pad\":\"";
        String suffix = "\"}";
        int padding = 65_536 - prefix.length() - suffix.length();

        apply(candidate, "candidate", prefix + "a".repeat(padding) + suffix).andExpect(status().isCreated());
        apply(candidate, "candidate", prefix + "a".repeat(padding + 1) + suffix)
                .andExpect(status().isPayloadTooLarge())
                .andExpect(content().contentTypeCompatibleWith("application/problem+json"));
    }

    @Test
    void oversizeDeclaredBodyIs413EvenWithoutAToken() throws Exception {
        mvc.perform(post("/").contentType(MediaType.APPLICATION_JSON).content("a".repeat(65_537)))
                .andExpect(status().isPayloadTooLarge());
    }

    @Test
    void noTokenIs401OnEveryRoute() throws Exception {
        UUID id = UUID.randomUUID();
        mvc.perform(post("/").contentType(MediaType.APPLICATION_JSON).content(applyBody(id)))
                .andExpect(status().isUnauthorized());
        mvc.perform(get("/")).andExpect(status().isUnauthorized());
        mvc.perform(get("/" + id)).andExpect(status().isUnauthorized());
        mvc.perform(post("/" + id + "/withdraw")).andExpect(status().isUnauthorized());
        mvc.perform(post("/" + id + "/decision").contentType(MediaType.APPLICATION_JSON)
                .content("{\"decision\":\"accepted\"}")).andExpect(status().isUnauthorized());
    }

    // ---- read -------------------------------------------------------------------------------------------------------

    @Test
    void applicantAndOwningRecruiterCanReadAnApplicationOthersGet404() throws Exception {
        UUID job = seedJob(recruiter, "open");
        UUID id = applyAs(candidate, job);

        read(id, candidate, "candidate").andExpect(status().isOk()).andExpect(jsonPath("$.id").value(id.toString()));
        read(id, recruiter, "recruiter").andExpect(status().isOk());
        read(id, otherRecruiter, "recruiter").andExpect(status().isNotFound())
                .andExpect(content().contentTypeCompatibleWith("application/problem+json"));
        read(id, otherCandidate, "candidate").andExpect(status().isNotFound());
        read(UUID.randomUUID(), candidate, "candidate").andExpect(status().isNotFound());
    }

    @Test
    void malformedIdIs400ForReads() throws Exception {
        mvc.perform(get("/not-an-id").header("Authorization", bearer(candidate, "candidate")))
                .andExpect(status().isBadRequest());
    }

    @Test
    void listIsOwnNewestFirstAndHonoursTheLimit() throws Exception {
        UUID job1 = seedJob(recruiter, "open");
        UUID job2 = seedJob(recruiter, "open");
        UUID job3 = seedJob(recruiter, "open");
        applyAs(candidate, job1);
        applyAs(candidate, job2);
        applyAs(otherCandidate, job3);
        applyAs(candidate, job3);

        list(candidate, "candidate", "")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(3))
                .andExpect(jsonPath("$[0].job_id").value(job3.toString()))
                .andExpect(jsonPath("$[2].job_id").value(job1.toString()));
        list(candidate, "candidate", "?limit=1")
                .andExpect(jsonPath("$.length()").value(1))
                .andExpect(jsonPath("$[0].job_id").value(job3.toString()));
        list(candidate, "candidate", "?limit=2").andExpect(jsonPath("$.length()").value(2));
        list(candidate, "candidate", "?limit=100").andExpect(status().isOk());
    }

    @Test
    void listLimitBoundsAre400() throws Exception {
        for (String query : new String[] {"?limit=0", "?limit=101", "?limit=abc", "?limit=-1", "?limit="}) {
            list(candidate, "candidate", query).andExpect(status().isBadRequest())
                    .andExpect(content().contentTypeCompatibleWith("application/problem+json"));
        }
    }

    @Test
    void recruiterCannotListApplicationsIs403() throws Exception {
        list(recruiter, "recruiter", "").andExpect(status().isForbidden());
    }

    // ---- withdraw ---------------------------------------------------------------------------------------------------

    @Test
    void applicantWithdrawsAndRepeatIsStill200WithoutANewEvent() throws Exception {
        UUID job = seedJob(recruiter, "open");
        UUID id = applyAs(candidate, job);

        withdraw(id, candidate, "candidate").andExpect(status().isOk()).andExpect(jsonPath("$.status").value("withdrawn"));
        withdraw(id, candidate, "candidate").andExpect(status().isOk());
        assertThat(count("outbox")).isEqualTo(2);
    }

    @Test
    void withdrawByAnotherCandidateIs404AndByARecruiterIs403WithNoChange() throws Exception {
        UUID job = seedJob(recruiter, "open");
        UUID id = applyAs(candidate, job);

        withdraw(id, otherCandidate, "candidate").andExpect(status().isNotFound());
        withdraw(id, recruiter, "recruiter").andExpect(status().isForbidden())
                .andExpect(content().contentTypeCompatibleWith("application/problem+json"));
        assertThat(statusOf(id)).isEqualTo("submitted");
        assertThat(count("outbox")).isEqualTo(1);
    }

    // ---- decision ---------------------------------------------------------------------------------------------------

    @Test
    void owningRecruiterAcceptsAndRejectsAndTheStatusChanges() throws Exception {
        UUID job = seedJob(recruiter, "open");
        UUID accepted = applyAs(candidate, job);
        decide(accepted, recruiter, "recruiter", "accepted").andExpect(status().isOk()).andExpect(jsonPath("$.status").value("accepted"));
        assertThat(statusOf(accepted)).isEqualTo("accepted");
        assertThat(types()).containsExactly("application.submitted", "application.accepted");

        UUID otherJob = seedJob(recruiter, "open");
        UUID rejected = applyAs(otherCandidate, otherJob);
        decide(rejected, recruiter, "recruiter", "rejected").andExpect(status().isOk()).andExpect(jsonPath("$.status").value("rejected"));
    }

    @Test
    void candidateCannotDecideIs403AndNonOwnerRecruiterGets404WithNoChange() throws Exception {
        UUID job = seedJob(recruiter, "open");
        UUID id = applyAs(candidate, job);

        decide(id, candidate, "candidate", "accepted").andExpect(status().isForbidden());
        decide(id, otherRecruiter, "recruiter", "accepted").andExpect(status().isNotFound());
        assertThat(statusOf(id)).isEqualTo("submitted");
        assertThat(count("outbox")).isEqualTo(1);
    }

    @Test
    void decisionValuesOtherThanAcceptedOrRejectedAre400() throws Exception {
        UUID job = seedJob(recruiter, "open");
        UUID id = applyAs(candidate, job);
        for (String body : new String[] {
                "{\"decision\":\"approved\"}", "{\"decision\":\"Accepted\"}", "{\"decision\":\"withdrawn\"}",
                "{\"decision\":\"\"}", "{\"decision\":\"accepted\\n\"}", "{\"decision\":1}", "{}", "{\"decision\":\"accepted\"} x"}) {
            mvc.perform(post("/" + id + "/decision").header("Authorization", bearer(recruiter, "recruiter"))
                            .contentType(MediaType.APPLICATION_JSON).content(body))
                    .andExpect(status().isBadRequest());
        }
        assertThat(statusOf(id)).isEqualTo("submitted");
    }

    @Test
    void conflictingDecisionIs409() throws Exception {
        UUID job = seedJob(recruiter, "open");
        UUID id = applyAs(candidate, job);
        decide(id, recruiter, "recruiter", "accepted").andExpect(status().isOk());

        decide(id, recruiter, "recruiter", "rejected").andExpect(status().isConflict())
                .andExpect(content().contentTypeCompatibleWith("application/problem+json"));
        withdraw(id, candidate, "candidate").andExpect(status().isConflict());
    }

    // ---- helpers ----------------------------------------------------------------------------------------------------

    private UUID applyAs(UUID who, UUID job) throws Exception {
        apply(who, "candidate", applyBody(job)).andExpect(status().isCreated());
        return applicationId(job, who);
    }

    private static String applyBody(UUID job) {
        return "{\"job_id\":\"" + job + "\"}";
    }

    private String bearer(UUID sub, String role) {
        return "Bearer " + Tokens.valid(sub.toString(), role);
    }

    private ResultActions apply(UUID who, String role, String body) throws Exception {
        return apply(who, role, body, MediaType.APPLICATION_JSON);
    }

    private ResultActions apply(UUID who, String role, String body, MediaType type) throws Exception {
        return mvc.perform(post("/").header("Authorization", bearer(who, role))
                .contentType(type).content(body.getBytes(StandardCharsets.UTF_8)));
    }

    private ResultActions read(UUID id, UUID who, String role) throws Exception {
        return mvc.perform(get("/" + id).header("Authorization", bearer(who, role)));
    }

    private ResultActions list(UUID who, String role, String query) throws Exception {
        return mvc.perform(get("/" + query).header("Authorization", bearer(who, role)));
    }

    private ResultActions withdraw(UUID id, UUID who, String role) throws Exception {
        return mvc.perform(post("/" + id + "/withdraw").header("Authorization", bearer(who, role)));
    }

    private ResultActions decide(UUID id, UUID who, String role, String decision) throws Exception {
        return mvc.perform(post("/" + id + "/decision")
                .header("Authorization", bearer(who, role))
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"decision\":\"" + decision + "\"}"));
    }

    private java.util.List<String> types() {
        return jdbc.sql("SELECT type FROM outbox ORDER BY seq").query(String.class).list();
    }
}
