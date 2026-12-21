package copper.smelter.task;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.junit.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class ValidateCopperModTaskTest {

    private static List<String> validate(String metaJson) {
        JsonObject meta = JsonParser.parseString(metaJson).getAsJsonObject();
        List<String> errors = new ArrayList<>();
        ValidateCopperModTask.validateMetaFields(meta, "copper.mod.json", errors);
        return errors;
    }

    @Test
    public void acceptsValidCustomEntrypointsAndLanguageAdapters() {
        List<String> errors = validate("""
                {
                  "id": "example:val",
                  "name": "Val",
                  "author": "Dev",
                  "version": "1.0.0",
                  "main": { "adapter": "kotlin", "value": "example.val.ValMod" },
                  "languageAdapters": {
                    "kotlin": "example.val.KotlinAdapter"
                  },
                  "custom": {
                    "alice:modmenu": { "badges": ["library"] },
                    "example:val": true
                  },
                  "entrypoints": {
                    "alice:modmenu": "example.val.Compat",
                    "alice:kt": { "adapter": "kotlin", "value": "example.val.KtCompat" },
                    "bob:api:hooks": [
                      "example.val.HookA",
                      "example.val.HookB::INSTANCE",
                      { "adapter": "kotlin", "value": "example.val.KtHook" }
                    ]
                  }
                }
                """);
        assertTrue("Unexpected errors: " + errors, errors.isEmpty());
    }

    @Test
    public void rejectsInvalidCustomNamespaces() {
        List<String> errors = validate("""
                {
                  "id": "example:val",
                  "name": "Val",
                  "author": "Dev",
                  "version": "1.0.0",
                  "main": "example.val.ValMod",
                  "custom": {
                    "modmenu": {},
                    "mindustry:foo": {},
                    "author:my-mod": {}
                  }
                }
                """);
        assertFalse(errors.isEmpty());
        assertTrue(errors.stream().anyMatch(e -> e.contains("'modmenu'")));
        assertTrue(errors.stream().anyMatch(e -> e.contains("'mindustry:foo'")));
        assertTrue(errors.stream().anyMatch(e -> e.contains("'author:my-mod'")));
    }

    @Test
    public void rejectsReservedDefaultLanguageAdapterAndInvalidEntrypoints() {
        List<String> errors = validate("""
                {
                  "id": "example:val",
                  "name": "Val",
                  "author": "Dev",
                  "version": "1.0.0",
                  "main": "example.val.ValMod",
                  "languageAdapters": {
                    "default": "example.val.Bad"
                  },
                  "entrypoints": {
                    "alice:api": ["example.val.Bad::", "example.val.Has Space"],
                    "bob:api": 123
                  }
                }
                """);
        assertFalse(errors.isEmpty());
        assertTrue(errors.stream().anyMatch(e -> e.contains("reserved language adapter 'default'")));
        assertTrue(errors.stream().anyMatch(e -> e.contains("Bad::")));
        assertTrue(errors.stream().anyMatch(e -> e.contains("Has Space")));
        assertTrue(errors.stream().anyMatch(e -> e.contains("bob:api")));
    }
}
