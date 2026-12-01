package com.mineledger.backend;

import java.io.IOException;
import java.io.StringReader;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.function.Function;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParseException;
import com.google.gson.JsonParser;
import com.google.gson.Strictness;
import com.google.gson.stream.JsonReader;
import com.google.gson.stream.JsonToken;
import com.mineledger.accounting.mastery.AnswerOption;
import com.mineledger.accounting.mastery.Assignment.Availability;
import com.mineledger.backend.RemoteCurriculum.*;
import com.mineledger.backend.auth.AccountApi.RemoteUser;
import com.mineledger.backend.auth.AccountApi.Role;
import com.mineledger.backend.auth.AuthSettings;
import com.mineledger.backend.online.RemoteProfile;
import com.mineledger.backend.online.RemoteProgress;
import com.mineledger.education.lesson.ConceptLesson;

/**
 * Strict mapping from backend response bodies to {@link RemoteCurriculum} records. Required fields must be
 * present with the right type; nothing is defaulted or invented. Fields this client does not know are ignored,
 * so an answer key could never be carried into a typed object even if a server sent one.
 * Every failure is a {@link BackendException.Kind#MALFORMED_RESPONSE}.
 */
public final class BackendJson {
    public static Health health(String body) { return parse(body, "health", root -> {
        JsonObject o = object(root, "health");
        return new Health(text(o, "status"), text(o, "database"));
    }); }

    public static Meta meta(String body) { return parse(body, "server description", root -> {
        JsonObject o = object(root, "server description");
        JsonElement versions = field(o, "curriculum_schema_versions");
        if (!versions.isJsonArray()) throw bad("\"curriculum_schema_versions\" must be a list");
        List<Integer> schemas = new ArrayList<>();
        for (int i = 0; i < versions.getAsJsonArray().size(); i++) {
            JsonObject holder = new JsonObject();
            holder.add("curriculum_schema_versions", versions.getAsJsonArray().get(i));
            schemas.add(integer(holder, "curriculum_schema_versions"));
        }
        return new Meta(integer(o, "api_version"), schemas, integer(o, "course_count"));
    }); }

    public static List<CourseSummary> courses(String body) { return parse(body, "course list", root -> {
        List<CourseSummary> courses = new ArrayList<>();
        for (JsonObject o : objects(root, "course list")) {
            courses.add(new CourseSummary(text(o, "id"), text(o, "title"), text(o, "description"), ids(o, "unit_ids")));
        }
        unique(courses.stream().map(CourseSummary::id).toList(), "course");
        return List.copyOf(courses);
    }); }

    public static CourseDetail course(String body) { return parse(body, "course", root -> {
        JsonObject o = object(root, "course");
        List<UnitSummary> units = new ArrayList<>();
        for (JsonObject u : objects(field(o, "units"), "units")) {
            units.add(new UnitSummary(text(u, "id"), positive(u, "number"), text(u, "title"), text(u, "description"),
                    ids(u, "assignment_ids")));
        }
        unique(units.stream().map(UnitSummary::id).toList(), "unit");
        return new CourseDetail(text(o, "id"), text(o, "title"), text(o, "description"), units);
    }); }

    public static UnitDetail unit(String body) { return parse(body, "unit", root -> {
        JsonObject o = object(root, "unit");
        List<AssignmentSummary> assignments = new ArrayList<>();
        for (JsonObject a : objects(field(o, "assignments"), "assignments")) {
            assignments.add(new AssignmentSummary(text(a, "id"), text(a, "title"), text(a, "description"),
                    availability(a), ids(a, "concept_ids")));
        }
        unique(assignments.stream().map(AssignmentSummary::id).toList(), "assignment");
        return new UnitDetail(text(o, "id"), text(o, "course_id"), positive(o, "number"), text(o, "title"),
                text(o, "description"), assignments);
    }); }

    public static AssignmentDetail assignment(String body) { return parse(body, "assignment", root -> {
        JsonObject o = object(root, "assignment");
        List<ConceptSummary> concepts = new ArrayList<>();
        for (JsonObject c : objects(field(o, "concepts"), "concepts")) {
            concepts.add(new ConceptSummary(text(c, "id"), text(c, "title"), text(c, "description"),
                    positive(c, "required_correct_answers"), integer(c, "question_count"), nullableText(c, "lesson_id")));
        }
        unique(concepts.stream().map(ConceptSummary::id).toList(), "concept");
        return new AssignmentDetail(text(o, "id"), text(o, "unit_id"), text(o, "title"), text(o, "description"),
                availability(o), concepts);
    }); }

    public static ConceptDetail concept(String body) { return parse(body, "concept", root -> {
        JsonObject o = object(root, "concept");
        String id = text(o, "id");
        JsonElement lesson = field(o, "lesson");
        return new ConceptDetail(id, text(o, "assignment_id"), text(o, "title"), text(o, "description"),
                positive(o, "required_correct_answers"), ids(o, "question_ids"),
                lesson.isJsonNull() ? Optional.empty() : Optional.of(lesson(object(lesson, "lesson"), id)));
    }); }

    public static AssignmentQuestions questions(String body) { return parse(body, "assignment questions", root -> {
        JsonObject o = object(root, "assignment questions");
        List<Question> questions = new ArrayList<>();
        for (JsonObject q : objects(field(o, "questions"), "questions")) {
            String id = text(q, "id");
            if (!text(q, "type").equals("multiple_choice")) throw bad("question " + id + " has an unsupported type");
            List<AnswerOption> options = new ArrayList<>();
            for (JsonObject option : objects(field(q, "answer_options"), "answer_options")) {
                options.add(new AnswerOption(text(option, "id"), text(option, "text")));
            }
            if (options.isEmpty()) throw bad("question " + id + " has no answer options");
            unique(options.stream().map(AnswerOption::id).toList(), "option of question " + id);
            questions.add(new Question(id, text(q, "concept_id"), text(q, "prompt"), nullableText(q, "difficulty"), options));
        }
        unique(questions.stream().map(Question::id).toList(), "question");
        // Required like every other field: an answer must always be tied to the content it was loaded from.
        Optional<String> revision = Optional.of(text(o, "curriculum_revision"));
        if (!revision.get().matches("[0-9a-f]{1,64}")) throw bad("\"curriculum_revision\" is not a revision");
        return new AssignmentQuestions(text(o, "assignment_id"), revision, questions);
    }); }

    /** Empty when the server reports that sign-in is not configured. */
    public static Optional<AuthSettings> authSettings(String body) { return parse(body, "sign-in settings", root -> {
        JsonObject o = object(root, "sign-in settings");
        JsonElement enabled = field(o, "enabled");
        if (!enabled.isJsonPrimitive() || !enabled.getAsJsonPrimitive().isBoolean()) throw bad("\"enabled\" must be true or false");
        if (!enabled.getAsBoolean()) return Optional.<AuthSettings>empty();
        return Optional.of(new AuthSettings(text(o, "issuer"), text(o, "client_id"), text(o, "audience")));
    }); }

    /** The signed-in account. An unknown role is refused rather than guessed. */
    public static RemoteUser user(String body) { return parse(body, "account", root -> {
        JsonObject o = object(root, "account");
        String id = text(o, "id");
        try {
            if (!java.util.UUID.fromString(id).toString().equals(id)) throw new IllegalArgumentException();
        } catch (IllegalArgumentException exception) {
            throw bad("\"id\" must be a user ID");
        }
        Role role = switch (text(o, "role")) {
            case "student" -> Role.STUDENT;
            case "teacher" -> Role.TEACHER;
            default -> throw bad("\"role\" must be student or teacher");
        };
        return new RemoteUser(id, role);
    }); }

    /**
     * The signed-in person's profile. Text is reduced to one plain line, since a name is chosen by a person.
     * A profile the server calls complete must have a name; anything else is refused rather than guessed.
     */
    public static RemoteProfile profile(String body) { return parse(body, "profile", root -> {
        JsonObject o = object(root, "profile");
        Optional<String> name = nullableText(o, "display_name").map(RemoteProfile::plain).filter(text -> !text.isEmpty());
        boolean completed = flag(o, "onboarding_completed");
        if (completed && name.isEmpty()) throw bad("a completed profile must have a display name");
        return new RemoteProfile(name, nullableText(o, "verified_email").map(RemoteProfile::plain).filter(text -> !text.isEmpty()),
                completed, nullableText(o, "suggested_display_name").map(RemoteProfile::plain).filter(text -> !text.isEmpty()));
    }); }

    /** {@code GET /api/v1/progress}: the student's official XP and progress, as the server computed them. */
    public static RemoteProgress.Summary progressSummary(String body) { return parse(body, "progress", root -> {
        JsonObject o = object(root, "progress");
        List<RemoteProgress.Assignment> assignments = new ArrayList<>();
        for (JsonObject a : objects(field(o, "assignments"), "assignments")) assignments.add(assignmentProgress(a));
        unique(assignments.stream().map(RemoteProgress.Assignment::assignmentId).toList(), "assignment");
        return new RemoteProgress.Summary(integer(o, "total_xp"), assignments);
    }); }

    /** The server's answer to a submission. A verdict or reward that is missing or contradictory is refused. */
    public static RemoteProgress.SubmissionResult submissionResult(String body) { return parse(body, "submission result", root -> {
        JsonObject o = object(root, "submission result");
        RemoteProgress.Verdict verdict = switch (text(o, "status")) {
            case "correct" -> RemoteProgress.Verdict.CORRECT;
            case "incorrect" -> RemoteProgress.Verdict.INCORRECT;
            case "invalid_option" -> RemoteProgress.Verdict.INVALID_OPTION;
            default -> throw bad("\"status\" must be correct, incorrect or invalid_option");
        };
        boolean recharge = switch (text(o, "mode")) {
            case "graded" -> false;
            case "recharge" -> true;
            default -> throw bad("\"mode\" must be graded or recharge");
        };
        boolean credit = flag(o, "credit_earned");
        boolean completed = flag(o, "concept_completed");
        int xp = integer(o, "xp_awarded");
        if (flag(o, "correct") != (verdict == RemoteProgress.Verdict.CORRECT)) throw bad("\"correct\" contradicts \"status\"");
        if (credit && (recharge || verdict != RemoteProgress.Verdict.CORRECT) || completed && !credit || xp > 0 && !completed) {
            throw bad("the rewards contradict the verdict");
        }
        JsonElement selected = field(o, "selected_option_id");
        if (!selected.isJsonNull() && !isString(selected)) throw bad("\"selected_option_id\" must be text or null");
        return new RemoteProgress.SubmissionResult(text(o, "attempt_id"), recharge, text(o, "question_id"), text(o, "concept_id"),
                text(o, "assignment_id"), selected.isJsonNull() ? Optional.empty() : Optional.of(selected.getAsString()), verdict,
                text(o, "feedback"), credit, completed, xp, flag(o, "replayed"), integer(o, "total_xp"),
                assignmentProgress(object(field(o, "assignment"), "assignment")));
    }); }

    private static RemoteProgress.Assignment assignmentProgress(JsonObject o) {
        RemoteProgress.Status status = switch (text(o, "status")) {
            case "not_started" -> RemoteProgress.Status.NOT_STARTED;
            case "in_progress" -> RemoteProgress.Status.IN_PROGRESS;
            case "completed" -> RemoteProgress.Status.COMPLETED;
            default -> throw bad("\"status\" must be not_started, in_progress or completed");
        };
        List<RemoteProgress.Concept> concepts = new ArrayList<>();
        for (JsonObject c : objects(field(o, "concepts"), "concepts")) {
            int correct = integer(c, "correct_answers");
            int required = positive(c, "required_correct_answers");
            boolean completed = flag(c, "completed");
            List<String> credited = ids(c, "credited_question_ids");
            // "completed" is not checked against the counts: a completion is a stored fact that stays true when
            // the curriculum later asks for more correct answers or moves a credited question.
            if (correct != credited.size()) throw bad("concept progress is inconsistent");
            concepts.add(new RemoteProgress.Concept(text(c, "concept_id"), correct, required, completed, flag(c, "locked"),
                    integer(c, "xp_awarded"), credited, ids(c, "attempted_question_ids")));
        }
        unique(concepts.stream().map(RemoteProgress.Concept::conceptId).toList(), "concept");
        int completedConcepts = integer(o, "completed_concepts");
        int totalConcepts = integer(o, "total_concepts");
        Optional<String> current = nullableText(o, "current_concept_id");
        if (totalConcepts != concepts.size() || completedConcepts != concepts.stream().filter(RemoteProgress.Concept::completed).count()
                || current.isPresent() && concepts.stream().noneMatch(concept -> concept.conceptId().equals(current.get()))) {
            throw bad("assignment progress is inconsistent");
        }
        return new RemoteProgress.Assignment(text(o, "assignment_id"), status, completedConcepts, totalConcepts, integer(o, "xp_earned"),
                current, concepts);
    }

    private static boolean flag(JsonObject object, String key) {
        JsonElement value = field(object, key);
        if (!value.isJsonPrimitive() || !value.getAsJsonPrimitive().isBoolean()) throw bad("\"" + key + "\" must be true or false");
        return value.getAsBoolean();
    }

    /** FastAPI's {@code {"detail": "..."}} error text, if this body has one. Never throws. */
    public static Optional<String> errorDetail(String body) {
        try {
            JsonElement root = JsonParser.parseString(body);
            JsonElement detail = root.isJsonObject() ? root.getAsJsonObject().get("detail") : null;
            if (detail == null || !detail.isJsonPrimitive() || !detail.getAsJsonPrimitive().isString()) return Optional.empty();
            String text = detail.getAsString().strip();
            return text.isEmpty() ? Optional.empty() : Optional.of(text.length() > 160 ? text.substring(0, 160) + "..." : text);
        } catch (RuntimeException exception) {
            return Optional.empty();
        }
    }

    private static ConceptLesson lesson(JsonObject o, String conceptId) {
        List<ConceptLesson.WorkedExample> examples = new ArrayList<>();
        for (JsonObject e : objects(field(o, "worked_examples"), "worked_examples")) {
            examples.add(new ConceptLesson.WorkedExample(text(e, "title"), text(e, "scenario"), text(e, "calculation"),
                    text(e, "debit_entry"), text(e, "credit_entry"), text(e, "explanation")));
        }
        JsonElement takeaway = field(o, "takeaway");
        if (!isString(takeaway)) throw bad("\"takeaway\" must be a string");
        return new ConceptLesson(text(o, "id"), conceptId, text(o, "title"), text(o, "learning_objective"),
                text(o, "explanation"), ids(o, "accounting_rules"), examples, ids(o, "common_mistakes"), takeaway.getAsString());
    }

    private static <T> T parse(String body, String what, Function<JsonElement, T> mapper) {
        if (body.isBlank()) throw BackendException.malformed("the " + what + " is empty");
        JsonElement root;
        try (JsonReader reader = new JsonReader(new StringReader(body))) {
            reader.setStrictness(Strictness.STRICT);
            root = JsonParser.parseReader(reader);
            if (reader.peek() != JsonToken.END_DOCUMENT) throw new JsonParseException("trailing content");
        } catch (IOException | JsonParseException | IllegalStateException exception) {
            throw BackendException.malformed("the " + what + " is not valid JSON");
        }
        try {
            return mapper.apply(root);
        } catch (BackendException exception) {
            throw exception;
        } catch (RuntimeException exception) {
            // Domain constructors (AnswerOption, ConceptLesson) reject blank or missing content.
            throw BackendException.malformed("the " + what + " has invalid content (" + exception.getMessage() + ")");
        }
    }

    private static BackendException bad(String message) { return BackendException.malformed(message); }

    private static JsonObject object(JsonElement element, String what) {
        if (element == null || !element.isJsonObject()) throw bad("the " + what + " must be an object");
        return element.getAsJsonObject();
    }

    private static List<JsonObject> objects(JsonElement element, String what) {
        if (element == null || !element.isJsonArray()) throw bad("the " + what + " must be a list");
        List<JsonObject> result = new ArrayList<>();
        for (JsonElement item : element.getAsJsonArray()) result.add(object(item, "entry in " + what));
        return result;
    }

    private static JsonElement field(JsonObject object, String key) {
        JsonElement value = object.get(key);
        if (value == null) throw bad("missing field \"" + key + "\"");
        return value;
    }

    private static boolean isString(JsonElement value) {
        return value.isJsonPrimitive() && value.getAsJsonPrimitive().isString();
    }

    private static String text(JsonObject object, String key) {
        JsonElement value = field(object, key);
        if (!isString(value) || value.getAsString().isBlank()) throw bad("\"" + key + "\" must be non-blank text");
        return value.getAsString();
    }

    private static Optional<String> nullableText(JsonObject object, String key) {
        return field(object, key).isJsonNull() ? Optional.empty() : Optional.of(text(object, key));
    }

    private static int integer(JsonObject object, String key) {
        JsonElement value = field(object, key);
        try {
            if (!value.isJsonPrimitive() || !value.getAsJsonPrimitive().isNumber()) throw new ArithmeticException();
            int number = new BigDecimal(value.getAsString()).intValueExact();
            if (number < 0) throw new ArithmeticException();
            return number;
        } catch (ArithmeticException | NumberFormatException exception) {
            throw bad("\"" + key + "\" must be a non-negative whole number");
        }
    }

    private static int positive(JsonObject object, String key) {
        int number = integer(object, key);
        if (number < 1) throw bad("\"" + key + "\" must be at least 1");
        return number;
    }

    private static Availability availability(JsonObject object) {
        return switch (text(object, "availability")) {
            case "available" -> Availability.AVAILABLE;
            case "coming_soon" -> Availability.COMING_SOON;
            default -> throw bad("\"availability\" must be available or coming_soon");
        };
    }

    private static List<String> ids(JsonObject object, String key) {
        JsonElement value = field(object, key);
        if (!value.isJsonArray()) throw bad("\"" + key + "\" must be a list");
        List<String> result = new ArrayList<>();
        JsonArray array = value.getAsJsonArray();
        for (JsonElement item : array) {
            if (!isString(item) || item.getAsString().isBlank()) throw bad("\"" + key + "\" must contain non-blank text");
            result.add(item.getAsString());
        }
        return result;
    }

    private static void unique(List<String> ids, String what) {
        if (new HashSet<>(ids).size() != ids.size()) throw bad("duplicate " + what + " ID");
    }

    private BackendJson() { }
}
