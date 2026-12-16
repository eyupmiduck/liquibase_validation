class BadFixture {
    void test(Object dsl) {
        dsl.fetchOne("SELECT * FROM public.migration_run");
    }
}
