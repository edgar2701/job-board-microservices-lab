package jobs

import (
	"strings"
	"testing"
)

func validInput() CreateInput {
	return CreateInput{
		Title:       "Backend engineer",
		Description: "Build the jobs API.",
		Company:     "Acme",
		Location:    "Remote",
	}
}

func fieldsOf(in CreateInput) map[string]bool {
	out := map[string]bool{}
	for _, e := range Validate(in) {
		out[e.Field] = true
	}
	return out
}

func TestValidateAcceptsValidInput(t *testing.T) {
	if errs := Validate(validInput()); len(errs) != 0 {
		t.Fatalf("valid input rejected: %+v", errs)
	}
}

func TestValidateLengths(t *testing.T) {
	cases := []struct {
		name    string
		mutate  func(*CreateInput)
		field   string
		wantErr bool
	}{
		{"title empty", func(in *CreateInput) { in.Title = "" }, "title", true},
		{"title whitespace only", func(in *CreateInput) { in.Title = "   \t " }, "title", true},
		{"title 120 runes", func(in *CreateInput) { in.Title = strings.Repeat("a", 120) }, "title", false},
		{"title 121 runes", func(in *CreateInput) { in.Title = strings.Repeat("a", 121) }, "title", true},
		{"title 120 emoji accepted (runes, not bytes)", func(in *CreateInput) { in.Title = strings.Repeat("😀", 120) }, "title", false},
		{"title 121 emoji rejected", func(in *CreateInput) { in.Title = strings.Repeat("😀", 121) }, "title", true},
		{"title counted after trim", func(in *CreateInput) { in.Title = "  " + strings.Repeat("a", 120) + "  " }, "title", false},
		{"company empty", func(in *CreateInput) { in.Company = "" }, "company", true},
		{"company 121 runes", func(in *CreateInput) { in.Company = strings.Repeat("c", 121) }, "company", true},
		{"location empty", func(in *CreateInput) { in.Location = "" }, "location", true},
		{"location 121 runes", func(in *CreateInput) { in.Location = strings.Repeat("l", 121) }, "location", true},
		{"description empty", func(in *CreateInput) { in.Description = "" }, "description", true},
		{"description 4000 runes", func(in *CreateInput) { in.Description = strings.Repeat("d", 4000) }, "description", false},
		{"description 4001 runes", func(in *CreateInput) { in.Description = strings.Repeat("d", 4001) }, "description", true},
	}
	for _, c := range cases {
		t.Run(c.name, func(t *testing.T) {
			in := validInput()
			c.mutate(&in)
			got := fieldsOf(in)
			if c.wantErr && !got[c.field] {
				t.Fatalf("expected a %s error, got %v", c.field, got)
			}
			if !c.wantErr && len(got) != 0 {
				t.Fatalf("unexpected errors: %v", got)
			}
		})
	}
}

func TestValidateControlCharacters(t *testing.T) {
	cases := []struct {
		name    string
		mutate  func(*CreateInput)
		field   string
		wantErr bool
	}{
		{"NUL in title", func(in *CreateInput) { in.Title = "a\x00b" }, "title", true},
		{"BEL in title", func(in *CreateInput) { in.Title = "a\x07b" }, "title", true},
		{"lone newline in title", func(in *CreateInput) { in.Title = "a\nb" }, "title", true},
		{"tab in company", func(in *CreateInput) { in.Company = "a\tb" }, "company", true},
		{"DEL in location", func(in *CreateInput) { in.Location = "a\x7fb" }, "location", true},
		{"NUL in description", func(in *CreateInput) { in.Description = "a\x00b" }, "description", true},
		{"BEL in description", func(in *CreateInput) { in.Description = "a\x07b" }, "description", true},
		{"CR in description", func(in *CreateInput) { in.Description = "a\rb" }, "description", true},
		{"newline in description allowed", func(in *CreateInput) { in.Description = "line one\nline two" }, "description", false},
		{"tab in description allowed", func(in *CreateInput) { in.Description = "col\tcol" }, "description", false},
	}
	for _, c := range cases {
		t.Run(c.name, func(t *testing.T) {
			in := validInput()
			c.mutate(&in)
			got := fieldsOf(in)
			if c.wantErr && !got[c.field] {
				t.Fatalf("expected a %s error, got %v", c.field, got)
			}
			if !c.wantErr && len(got) != 0 {
				t.Fatalf("unexpected errors: %v", got)
			}
		})
	}
}

func TestValidateReportsEveryBadField(t *testing.T) {
	errs := Validate(CreateInput{})
	if len(errs) != 4 {
		t.Fatalf("got %d field errors, want 4 (title, description, company, location): %+v", len(errs), errs)
	}
}
