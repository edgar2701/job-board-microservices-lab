package jobs

import (
	"fmt"
	"unicode"
	"unicode/utf8"

	"jobboard/jobs/internal/httpx"
)

const (
	maxShortField  = 120
	maxDescription = 4000
)

// Validate checks a create request. Lengths are counted in runes after trimming. Control characters are
// rejected; a description may keep newlines and tabs. It returns one error per invalid field.
func Validate(in CreateInput) []httpx.FieldError {
	in = in.Trimmed()
	var errs []httpx.FieldError
	check := func(field, v string, max int, allowLayout bool) {
		n := utf8.RuneCountInString(v)
		if n < 1 || n > max {
			errs = append(errs, httpx.FieldError{Field: field, Message: fmt.Sprintf("must be 1 to %d characters", max)})
			return
		}
		for _, r := range v {
			if !unicode.IsControl(r) {
				continue
			}
			if allowLayout && (r == '\n' || r == '\t') {
				continue
			}
			errs = append(errs, httpx.FieldError{Field: field, Message: "must not contain control characters"})
			return
		}
	}
	check("title", in.Title, maxShortField, false)
	check("description", in.Description, maxDescription, true)
	check("company", in.Company, maxShortField, false)
	check("location", in.Location, maxShortField, false)
	return errs
}
