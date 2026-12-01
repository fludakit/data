package io.github.fludakit.data.it.profile;

import jakarta.data.page.CursoredPage;
import jakarta.data.page.PageRequest;
import jakarta.data.repository.CrudRepository;
import jakarta.data.repository.Find;
import jakarta.data.repository.OrderBy;
import jakarta.data.repository.Repository;

import java.util.List;

@Repository
public interface ProfileRepository extends CrudRepository<Profile, Long> {

    // Must stay a literal, not _Profile.ADDRESS_CITY: the processor proxies this annotation in the
    // round that still generates _Profile, so javac cannot inline the constant reference.
    @Find
    @OrderBy("address.city")
    List<Profile> orderedByCity();

    // Cursored paging over two to-many sorts, the hydrated education and the contacts element collection: both are
    // aggregate columns of the grouped shell, so the derived table's seek and ORDER BY name its aliases only.
    @Find
    @OrderBy("education.institution")
    @OrderBy("contacts.kind DESC")
    CursoredPage<Profile> byInstitutionThenContactKind(PageRequest pageRequest);

    // Cursored paging over a camelCase to-many sort: the key is the MIN of the mapped column year_start of
    // work_experiences, and the cursor reads it through getYearStart().
    @Find
    @OrderBy("workHistory.yearStart")
    CursoredPage<Profile> byEarliestStart(PageRequest pageRequest);

    // Cursored paging over a camelCase root scalar: the key is the mapped column full_name, not the raw
    // property text "fullName", which the profiles table has no column for.
    @Find
    @OrderBy("fullName")
    CursoredPage<Profile> byFullName(PageRequest pageRequest);

    // Cursored paging over the contacts element collection ONLY — no entity-collection sort in this method, so
    // the grouped LEFT JOIN projection never applies: the key is a correlated MIN(contact_points.kind) subquery,
    // and the row's contacts must still be hydrated for the cursor key to read back a real value instead of null.
    @Find
    @OrderBy("contacts.kind")
    CursoredPage<Profile> byContactKind(PageRequest pageRequest);
}
