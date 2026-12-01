package io.github.fludakit.data.it.profile;

import io.github.fludakit.data.it.DataSourceProducer;

import jakarta.data.Order;
import jakarta.data.Sort;
import jakarta.data.page.CursoredPage;
import jakarta.data.page.Page;
import jakarta.data.page.PageRequest;
import jakarta.inject.Inject;
import org.jboss.weld.junit5.auto.AddBeanClasses;
import org.jboss.weld.junit5.auto.AddPackages;
import org.jboss.weld.junit5.auto.EnableAutoWeld;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Flagship end-to-end pin for the navigable-stereotype directive: the profile fixture is a CV
 * aggregate mixing (a) composition entity collections ({@code workHistory}, {@code education} —
 * targets are managed {@code @Entity} classes with their own repositories and a bare inverse
 * {@code Profile profile} field), (b) an element collection of {@code @ValueObject} contacts
 * (child table {@code contact_points}), (c) navigable static-metamodel paths for sorting —
 * both through an embedded VO ({@code _Profile.address.city}) and through an entity collection
 * ({@code _Profile.workHistory.yearStart}), and (d) an {@code @Association} reference from
 * WorkExperience to Company, verifying that non-composing to-one associations work within a
 * cascaded entity collection.
 *
 * <p>Two framework gaps this flagship IT surfaced are closed: aggregate {@code save}/
 * {@code update}/{@code deleteById} now cascade composition entity collections (insert children with
 * the inverse fk taken from the root id; update replaces all child rows like element collections),
 * and the paged {@code findAll} join chain is spliced onto a root-table-QUALIFIED find constant so a
 * joined definition sharing the {@code id} column name is no longer ambiguous. The supported child-repo +
 * inverse-fk write path stays covered by {@link #aggregateRoundTripsAllCollections}.</p>
 */
@EnableAutoWeld
@AddPackages(Profile.class)
@AddBeanClasses({DataSourceProducer.class,
                 io.github.fludakit.jdbc.cdi.JdbcClientProducer.class,
                 io.github.fludakit.jdbc.cdi.ConverterRegistryProducer.class})
class ProfileCvTest {

    @Inject ProfileRepository profiles;
    @Inject CompanyRepository companies;
    @Inject WorkExperienceRepository workExperiences;
    @Inject EducationRepository educations;

    @Test
    void aggregateRoundTripsAllCollections() {
        Profile p = new Profile();
        p.setFullName("Ada Lovelace");
        Address address = new Address();
        address.setCity("London");
        address.setZip(12345);
        p.setAddress(address);
        p.getContacts().add(new ContactPoint("EMAIL", "ada@example.com"));
        p.getContacts().add(new ContactPoint("PHONE", "+44-20-7946-0000"));
        Profile saved = profiles.save(p);

        // The @Association Company must be saved independently before it can be referenced.
        Company ae = companies.save(new Company("Analytical Engines", "computing"));
        workExperiences.save(withProfile(new WorkExperience(ae, 1842, 1843), saved));
        Education edu = new Education("University of London", 1840);
        edu.setProfile(saved);
        educations.save(edu);

        Profile back = profiles.findById(saved.getId()).orElseThrow();
        assertThat(back.getFullName()).isEqualTo("Ada Lovelace");

        assertThat(back.getWorkHistory()).hasSize(1);
        assertThat(back.getWorkHistory().get(0).getCompany()).isNotNull();
        assertThat(back.getWorkHistory().get(0).getCompany().getId()).isEqualTo(ae.getId());
        assertThat(back.getWorkHistory().get(0).getYearStart()).isEqualTo(1842);
        assertThat(back.getEducation()).hasSize(1);
        assertThat(back.getEducation().get(0).getInstitution()).isEqualTo("University of London");
        assertThat(back.getEducation().get(0).getYear()).isEqualTo(1840);

        assertThat(back.getContacts()).hasSize(2);
        assertThat(back.getContacts()).extracting(ContactPoint::getKind)
                .containsExactlyInAnyOrder("EMAIL", "PHONE");

        WorkExperience member = back.getWorkHistory().get(0);
        assertThat(member.getId()).isNotNull();
        WorkExperience direct = workExperiences.findById(member.getId()).orElseThrow();
        assertThat(direct.getId()).isEqualTo(member.getId());
        assertThat(direct.getCompany()).isNotNull();
        assertThat(direct.getCompany().getId()).isEqualTo(ae.getId());
        assertThat(direct.getProfile()).isNotNull();
        assertThat(direct.getProfile().getId()).isEqualTo(saved.getId());
        assertThat(direct.getProfile().getFullName()).isNull();
    }

    @Test
    void aggregateSaveCascadesCompositionEntityCollections() {
        // The @Association Company must be saved independently — @Association is non-composing,
        // so the aggregate cascade binds the FK (company_id) but does not persist the Company.
        Company ae = companies.save(new Company("Analytical Engines", "computing"));

        Profile p = new Profile();
        p.setFullName("Ada Lovelace");
        p.getWorkHistory().add(new WorkExperience(ae, 1842, 1843));
        p.getEducation().add(new Education("University of London", 1840));
        Profile saved = profiles.save(p);

        Profile back = profiles.findById(saved.getId()).orElseThrow();
        assertThat(back.getWorkHistory()).hasSize(1);
        assertThat(back.getWorkHistory().get(0).getCompany()).isNotNull();
        assertThat(back.getWorkHistory().get(0).getCompany().getId()).isEqualTo(ae.getId());
        assertThat(back.getWorkHistory().get(0).getYearStart()).isEqualTo(1842);
        assertThat(back.getWorkHistory().get(0).getYearEnd()).isEqualTo(1843);
        assertThat(back.getWorkHistory().get(0).getId()).isNotNull();
        assertThat(back.getEducation()).hasSize(1);
        assertThat(back.getEducation().get(0).getInstitution()).isEqualTo("University of London");
        assertThat(back.getEducation().get(0).getYear()).isEqualTo(1840);
        assertThat(back.getEducation().get(0).getId()).isNotNull();

        Long weId = back.getWorkHistory().get(0).getId();
        WorkExperience direct = workExperiences.findById(weId).orElseThrow();
        assertThat(direct.getId()).isEqualTo(weId);
        assertThat(direct.getCompany()).isNotNull();
        assertThat(direct.getCompany().getId()).isEqualTo(ae.getId());

        profiles.save(back);
        Profile replaced = profiles.findById(saved.getId()).orElseThrow();
        assertThat(replaced.getWorkHistory()).hasSize(1);
        assertThat(replaced.getEducation()).hasSize(1);
    }

    @Test
    void sortThroughCollectionPathContributesJoin() {
        // The @Association Company must be saved independently before referencing.
        Company zeta = companies.save(new Company("Zeta Corp", "industry"));
        Company alpha = companies.save(new Company("Alpha Ltd", "industry"));

        Profile ada = profile("Ada", "London");
        ada.getWorkHistory().add(new WorkExperience(zeta, 1952, 1953));
        Profile grace = profile("Grace", "New York");
        grace.getWorkHistory().add(new WorkExperience(alpha, 1842, 1843));
        Profile rene = profile("Rene", "Paris");
        profiles.save(ada);
        profiles.save(grace);
        profiles.save(rene);

        Page<Profile> page = profiles.findAll(
                PageRequest.ofPage(1).size(10), Order.by(_Profile.workHistory.get(_WorkExperience.yearStart).asc()));

        // LEFT JOIN semantics: both work-history owners come back ordered by yearStart ASC
        // (Grace 1842 before Ada 1952) and the childless Rene is still present.
        assertThat(page.content()).isNotEmpty();
        List<String> names = page.content().stream().map(Profile::getFullName).toList();
        assertThat(names).contains("Rene");
        int graceAt = names.indexOf("Grace");
        int adaAt = names.indexOf("Ada");
        assertThat(graceAt).isNotNegative();
        assertThat(adaAt).isNotNegative();
        assertThat(graceAt).isLessThan(adaAt);
    }

    @Test
    void navigableEmbeddedPathSortStillWorks() {
        profiles.save(profile("Beta", "Zürich"));
        profiles.save(profile("Alpha", "Aarau"));

        Page<Profile> page = profiles.findAll(
                PageRequest.ofPage(1).size(10), Order.by(_Profile.address.get(_Address.city).asc()));
        assertThat(page.content()).extracting(p -> p.getAddress().getCity())
                .containsExactly("Aarau", "Zürich");
    }

    @Test
    void toManySortReturnsEachRootOnce() {
        // Ada's two work experiences have yearStart 1842 and 1850, so the MIN(yearStart) aggregate
        // sort key is 1842 (Ada) and 1952 (Grace). The sort must return each profile exactly ONCE.
        // A LEFT JOIN here would fan out to three join rows and duplicate the two-child root.
        Company alpha = companies.save(new Company("alpha", "industry"));
        Company zeta = companies.save(new Company("zeta", "industry"));
        Company beta = companies.save(new Company("Beta", "industry"));

        Profile ada = profile("Ada", "London");
        ada.getWorkHistory().add(new WorkExperience(alpha, 1842, 1843));
        ada.getWorkHistory().add(new WorkExperience(zeta, 1850, 1851));
        Profile grace = profile("Grace", "New York");
        grace.getWorkHistory().add(new WorkExperience(beta, 1952, 1952));
        profiles.save(ada);
        profiles.save(grace);

        Page<Profile> page = profiles.findAll(
                PageRequest.ofPage(1).size(10), Order.by(_Profile.workHistory.get(_WorkExperience.yearStart).asc()));
        assertThat(page.content()).extracting(Profile::getFullName)
                .containsExactly("Ada", "Grace");
        assertThat(page.content())
                .extracting(p -> p.getWorkHistory().stream().map(WorkExperience::getYearStart)
                        .min(Integer::compareTo).orElseThrow())
                .containsExactly(1842, 1952);
    }

    @Test
    void cursoredPageOverTwoToManySortsWalksEveryProfileOnce() {
        // Keyed by MIN(education.institution) ASC, then MAX(contacts.kind) DESC, then the id: Dee (Bristol), Bea
        // (Cambridge over Oxford; PHONE over EMAIL), Ada and Cy (Cambridge, EMAIL; by id), Eve (Durham). The
        // contacts key used to be a subquery outside the derived table, where profiles is not in scope, so the
        // first page already failed. Size 2 crosses the boundaries on the contacts key and on the institution;
        // size 3 crosses the tie on both keys, broken by the id.
        Profile ada = profiles.save(cv("Ada", List.of("Cambridge"), List.of("EMAIL")));
        Profile bea = profiles.save(cv("Bea", List.of("Oxford", "Cambridge"), List.of("EMAIL", "PHONE")));
        Profile cy = profiles.save(cv("Cy", List.of("Cambridge"), List.of("EMAIL")));
        Profile dee = profiles.save(cv("Dee", List.of("Bristol"), List.of("EMAIL")));
        Profile eve = profiles.save(cv("Eve", List.of("Durham"), List.of("PHONE", "FAX")));

        CursoredPage<Profile> first = profiles.byInstitutionThenContactKind(PageRequest.ofSize(2));
        assertThat(first.content()).extracting(Profile::getId).containsExactly(dee.getId(), bea.getId());
        assertThat(first.totalElements()).isEqualTo(5);
        CursoredPage<Profile> second = profiles.byInstitutionThenContactKind(first.nextPageRequest());
        assertThat(second.content()).extracting(Profile::getId).containsExactly(ada.getId(), cy.getId());
        CursoredPage<Profile> third = profiles.byInstitutionThenContactKind(second.nextPageRequest());
        assertThat(third.content()).extracting(Profile::getId).containsExactly(eve.getId());
        assertThat(third.hasNext()).isFalse();

        CursoredPage<Profile> firstOfThree = profiles.byInstitutionThenContactKind(PageRequest.ofSize(3));
        assertThat(firstOfThree.content()).extracting(Profile::getId)
                .containsExactly(dee.getId(), bea.getId(), ada.getId());
        CursoredPage<Profile> secondOfThree = profiles.byInstitutionThenContactKind(firstOfThree.nextPageRequest());
        assertThat(secondOfThree.content()).extracting(Profile::getId).containsExactly(cy.getId(), eve.getId());
        assertThat(secondOfThree.hasNext()).isFalse();
    }

    @Test
    void cursoredPageOverACamelCaseToManySortReadsTheMappedColumn() {
        // Keyed by MIN(work_experiences.year_start), then the id: Dee (1830, though she also started in 1990), Ada
        // and Cy (1842, Ada also in 1850; by id), Eve (1875), Bea (1900). The key used to name the Java property,
        // "yearStart", which work_experiences has no column for, so the first page already failed. Size 2 crosses
        // the tie on 1842, broken by the id.
        Company acme = companies.save(new Company("Acme", "industry"));
        Profile ada = profiles.save(career("Ada", acme, 1850, 1842));
        Profile bea = profiles.save(career("Bea", acme, 1900));
        Profile cy = profiles.save(career("Cy", acme, 1842));
        Profile dee = profiles.save(career("Dee", acme, 1990, 1830));
        Profile eve = profiles.save(career("Eve", acme, 1875));

        CursoredPage<Profile> first = profiles.byEarliestStart(PageRequest.ofSize(2));
        assertThat(first.content()).extracting(Profile::getId).containsExactly(dee.getId(), ada.getId());
        assertThat(first.totalElements()).isEqualTo(5);
        CursoredPage<Profile> second = profiles.byEarliestStart(first.nextPageRequest());
        assertThat(second.content()).extracting(Profile::getId).containsExactly(cy.getId(), eve.getId());
        CursoredPage<Profile> third = profiles.byEarliestStart(second.nextPageRequest());
        assertThat(third.content()).extracting(Profile::getId).containsExactly(bea.getId());
        assertThat(third.hasNext()).isFalse();
    }

    @Test
    void cursoredPageOverACamelCaseLocalSortReadsTheMappedColumn() {
        // Keyed by full_name ASC: Ada, Bea, Cy, Dee, Eve, already unique so no id tie-breaker is needed. The
        // key used to be the raw property path "fullName", which the profiles table has no column for, so the
        // first page already failed with a column-not-found SQL error.
        Profile ada = profiles.save(profile("Ada", "London"));
        Profile bea = profiles.save(profile("Bea", "Paris"));
        Profile cy = profiles.save(profile("Cy", "Berlin"));
        Profile dee = profiles.save(profile("Dee", "Madrid"));
        Profile eve = profiles.save(profile("Eve", "Rome"));

        CursoredPage<Profile> first = profiles.byFullName(PageRequest.ofSize(2));
        assertThat(first.content()).extracting(Profile::getId).containsExactly(ada.getId(), bea.getId());
        assertThat(first.totalElements()).isEqualTo(5);
        CursoredPage<Profile> second = profiles.byFullName(first.nextPageRequest());
        assertThat(second.content()).extracting(Profile::getId).containsExactly(cy.getId(), dee.getId());
        CursoredPage<Profile> third = profiles.byFullName(second.nextPageRequest());
        assertThat(third.content()).extracting(Profile::getId).containsExactly(eve.getId());
        assertThat(third.hasNext()).isFalse();
    }

    @Test
    void cursoredPageOverContactKindOnlyAdvancesPastPageOneWithoutRepeating() {
        // Keyed by MIN(contact_points.kind) ASC, then the id: Ada and Bea share MIN "EMAIL" (tied, broken by id),
        // Cy is "FAX", Dee is "PHONE". contacts is an element collection with no entity-collection sort in this
        // finder, so the SQL key is a correlated subquery and the Java key is read back from the hydrated contacts
        // list. Before the fix, nothing hydrated it, so every row's key was null and page two repeated page one
        // instead of advancing to Cy and Dee (":cursor0 IS NULL" doubles as "first page").
        Profile ada = profiles.save(cv("Ada", List.of(), List.of("EMAIL")));
        Profile bea = profiles.save(cv("Bea", List.of(), List.of("PHONE", "EMAIL")));
        Profile cy = profiles.save(cv("Cy", List.of(), List.of("FAX")));
        Profile dee = profiles.save(cv("Dee", List.of(), List.of("PHONE")));

        CursoredPage<Profile> first = profiles.byContactKind(PageRequest.ofSize(2));
        assertThat(first.content()).extracting(Profile::getId).containsExactly(ada.getId(), bea.getId());
        assertThat(first.totalElements()).isEqualTo(4);

        CursoredPage<Profile> second = profiles.byContactKind(first.nextPageRequest());
        assertThat(second.content()).extracting(Profile::getId).containsExactly(cy.getId(), dee.getId());
        assertThat(second.hasNext()).isFalse();
        assertThat(second.content()).doesNotContainAnyElementsOf(first.content());
    }

    @Test
    void offsetPageWithoutRequestedTotalReportsHasNextCorrectlyOnAFullLastPage() {
        // requestTotal(false): hasNext() cannot fall back on the COUNT total, so it must come from an
        // overfetched extra row, not from "content.size() == pageRequest.size()" — the same heuristic
        // bug as the cursor one, exposed here whenever the true last page happens to be exactly full.
        profiles.save(profile("Ada", "London"));
        profiles.save(profile("Bea", "Paris"));
        profiles.save(profile("Cy", "Berlin"));
        profiles.save(profile("Dee", "Madrid"));

        Order<Profile> byFullName = Order.by(Sort.asc("fullName"));
        Page<Profile> first = profiles.findAll(PageRequest.ofPage(1, 2, false), byFullName);
        assertThat(first.content()).extracting(Profile::getFullName).containsExactly("Ada", "Bea");
        assertThat(first.hasTotals()).isFalse();
        assertThat(first.hasNext()).isTrue();

        Page<Profile> second = profiles.findAll(PageRequest.ofPage(2, 2, false), byFullName);
        assertThat(second.content()).extracting(Profile::getFullName).containsExactly("Cy", "Dee");
        assertThat(second.hasNext()).isFalse();
    }

    /** A profile with one education per institution and one contact point per kind. */
    private static Profile cv(String fullName, List<String> institutions, List<String> contactKinds) {
        Profile p = new Profile();
        p.setFullName(fullName);
        for (String institution : institutions) {
            p.getEducation().add(new Education(institution, 1840));
        }
        for (String kind : contactKinds) {
            p.getContacts().add(new ContactPoint(kind, kind.toLowerCase() + "@example.com"));
        }
        return p;
    }

    /** A profile with one work experience at {@code company} per start year, each ending a year later. */
    private static Profile career(String fullName, Company company, int... yearStarts) {
        Profile p = new Profile();
        p.setFullName(fullName);
        for (int yearStart : yearStarts) {
            p.getWorkHistory().add(new WorkExperience(company, yearStart, yearStart + 1));
        }
        return p;
    }

    private static Profile profile(String fullName, String city) {
        Profile p = new Profile();
        p.setFullName(fullName);
        Address a = new Address();
        a.setCity(city);
        p.setAddress(a);
        return p;
    }

    private static WorkExperience withProfile(WorkExperience we, Profile profile) {
        we.setProfile(profile);
        return we;
    }
}
