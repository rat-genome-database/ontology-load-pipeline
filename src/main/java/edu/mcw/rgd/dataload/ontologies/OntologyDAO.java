package edu.mcw.rgd.dataload.ontologies;

import edu.mcw.rgd.dao.impl.*;
import edu.mcw.rgd.dao.spring.IntStringMapQuery;
import edu.mcw.rgd.dao.spring.StringListQuery;
import edu.mcw.rgd.dao.spring.StringMapQuery;
import edu.mcw.rgd.datamodel.*;
import edu.mcw.rgd.datamodel.ontologyx.*;
import edu.mcw.rgd.process.CounterPool;
import edu.mcw.rgd.process.Utils;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.springframework.jdbc.object.BatchSqlUpdate;
import org.springframework.jdbc.object.MappingSqlQuery;

import javax.sql.DataSource;
import java.sql.*;
import java.util.*;
import java.util.Date;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * wrapper class to manage all interactions with database
 */
public class OntologyDAO {

    boolean readOnlyMode = false;

    AnnotationDAO annotDAO = new AnnotationDAO();
    OmimDAO omimDAO = new OmimDAO();
    OntologyXDAO dao = new OntologyXDAO();
    PathwayDAO pathwayDAO = new PathwayDAO();
    RGDManagementDAO rgdDAO = new RGDManagementDAO();

    protected final Logger logStatus = LogManager.getLogger("status");
    protected final Logger logInsertedTerms = LogManager.getLogger("insertedTerms");
    protected final Logger logInsertedXRefs = LogManager.getLogger("insertedXRefs");
    protected final Logger logDeletedXRefs = LogManager.getLogger("deletedXRefs");
    protected final Logger logDescChangedXRefs = LogManager.getLogger("descChangedXRefs");
    protected final Logger logInsertedDags = LogManager.getLogger("insertedDags");
    protected final Logger logDeletedDags = LogManager.getLogger("deletedDags");

    private Set<String> ontologiesWithSuppressedTermObsoletion;

    public String getConnectionInfo() {
        return dao.getConnectionInfo();
    }

    /**
     * get ontology object given ont_id
     * @param ontId ontology id
     * @return Ontology object or null if ont_id is invalid
     * @throws Exception if something wrong happens in spring framework
     */
    public Ontology getOntology(String ontId) throws Exception {
        return dao.getOntology(ontId);
    }

    /**
     * get an ontology term given term accession id
     * @param termAcc term accession id
     * @return OntTerm object if given term found in database or null otherwise
     * @throws Exception if something wrong happens in spring framework
     */
    public Term getTerm(String termAcc) throws Exception {

        return termAcc==null ? null : dao.getTermWithStatsCached(termAcc);
    }

    public Term getRdoTermByTermName(String term) throws Exception {

        // original query ic case sensitive
        //return dao.getTermByTermName(term, "RDO");

        String sql = "SELECT * FROM ont_terms WHERE LOWER(term)=LOWER(?) AND ont_id=?";
        List terms = dao.executeTermQuery(sql, new Object[]{term, "RDO"});
        return terms.isEmpty() ? null : (Term)terms.get(0);
    }

    /**
     * insert ontology term into database if it does not exist
     * @param term OntTerm object to be inserted
     * @param counters CounterPool object
     * @throws Exception if something wrong happens in spring framework
     */
    public void insertTerm(Term term, CounterPool counters) throws Exception {

        // extra check: ids parentTermAcc normalized
        fixTermNameDefComment(term);
        int r = dao.insertTerm(term);
        if( r!=0 ) {
            logInsertedTerms.debug("INSERT|"+term.dump("|"));
            counters.increment("TERMS_INSERTED_"+term.getOntologyId());
        }
    }

    /**
     * update ontology term in the database
     * @param term OntTerm object to be inserted
     * @return count of rows affected
     * @throws Exception if something wrong happens in spring framework
     */
    public int updateTerm(Term term) throws Exception {

        fixTermNameDefComment(term);
        return dao.updateTerm(term);
    }

    private void fixTermName(Term term) {
        String termName = term.getTerm();

        // sometimes terms with null term names are found in database (due to a logic flaw in the pipeline?)
        // so we fix that here: if term name is not given, it will be set to a single space
        //   obsolete terms are exempt: they legitimately may have no name, so we leave it as-is and
        //   do not report it (otherwise every run flags a spurious blank-vs-null term name change)
        if( !term.isObsolete() && (termName==null || termName.trim().isEmpty()) ) {
            term.setTerm(" ");

            // log all occurrences of fixed term names to error log
            logStatus.warn("term "+term.getAccId()+" has no term name");
        }

        if(Utils.isStringEmpty(term.getAccId()) ) {
            logStatus.warn("term "+termName+" has no term acc!!!");
        }
    }

    private void fixTermNameDefComment(Term term) {
        fixTermName(term);

        // fix term definition: replace any tabs and new lines with spaces
        String txt = term.getDefinition();
        if( txt!=null ) {
            if( txt.contains("\t") ) {
                txt = txt.replace('\t', ' ');
                term.setDefinition(txt);
            }
            if( txt.contains("\n") ) {
                txt = txt.replace('\n', ' ');
                term.setDefinition(txt);
            }
            if( txt.contains("\r") ) {
                txt = txt.replace('\r', ' ');
                term.setDefinition(txt);
            }
        }

        // fix term comment: replace any tabs and new lines with spaces
        txt = term.getComment();
        if( txt!=null ) {
            if( txt.contains("\t") ) {
                txt = txt.replace('\t', ' ');
                term.setComment(txt);
            }
            if( txt.contains("\n") ) {
                txt = txt.replace('\n', ' ');
                term.setComment(txt);
            }
            if( txt.contains("\r") ) {
                txt = txt.replace('\r', ' ');
                term.setComment(txt);
            }
        }
    }

    public int deleteDag(TermDagEdge dag) throws Exception {

        logDeletedDags.debug(dag.dump("|"));
        return dao.deleteDag(dag);
    }

    /**
     * delete all dags for given ontology
     * @param ontId ontology id
     * @param cutoffDate cut off date
     * @return count of rows affected
     * @throws Exception if something wrong happens in spring framework
     */
    public int deleteDags(String ontId, Date cutoffDate) throws Exception {

        for( TermDagEdge dag: dao.getStaleDags(ontId, cutoffDate) ) {
            logDeletedDags.debug(dag.dump("|"));
        }
        return dao.deleteStaleDags(ontId, cutoffDate);
    }

    /**
     * dump to log file all inserted dags for given ontology
     * @param ontId ontology id
     * @param cutoffDate cut off date
     * @return count of rows affected
     * @throws Exception if something wrong happens in spring framework
     */
    public int dumpInsertedDags(String ontId, Date cutoffDate) throws Exception {

        List<TermDagEdge> newDags = dao.getNewDags(ontId, cutoffDate);
        for( TermDagEdge dag: newDags ) {
            logInsertedDags.debug(dag.dump("|"));
        }
        return newDags.size();
    }

    /**
     * insert a new dag edge into ONT_DAG table, or update the relation of an existing dag edge
     * @param parentTermAcc parent term accession id
     * @param childTermAcc child term accession id
     * @param relId relation id
     * @return true if the dag edge already existed with a different relation (relation changed)
     * @throws Exception if something wrong happens in spring framework
     */
    public boolean insertDag(String parentTermAcc, String childTermAcc, String relId) throws Exception {

        String sql = "SELECT ont_rel_id FROM ont_dag WHERE parent_term_acc=? AND child_term_acc=?";
        List<String> oldRelIds = StringListQuery.execute(dao, sql, parentTermAcc, childTermAcc);
        boolean relationChanged = !oldRelIds.isEmpty() && !oldRelIds.contains(relId);
        if( relationChanged ) {
            logInsertedDags.debug("RELATION CHANGED "+parentTermAcc+"|"+childTermAcc+"|"+oldRelIds+" ==> "+relId);
        }

        dao.upsertDag(parentTermAcc, childTermAcc, relId);
        return relationChanged;
    }

    /**
     * get list of all synonyms for given term
     * @param termAcc term accession id
     * @return list of all synonyms
     * @throws Exception if something wrong happens in spring framework
     */
    public List<TermSynonym> getTermSynonyms(String termAcc) throws Exception {

        List<TermSynonym> results = _termSynonymCache.get(termAcc);
        if( results==null ) {
            results = dao.getTermSynonyms(termAcc);
            _termSynonymCache.put(termAcc, results);
        }
        return results;
    }
    Map<String, List<TermSynonym>> _termSynonymCache = new ConcurrentHashMap<>();


    public List<Term> getTermsBySynonym(String ontId, String synonymToMatch) throws Exception {
        return dao.getTermsBySynonym(ontId, synonymToMatch, "exact");
    }

    public List<Term> getRdoTermsBySynonym(String synonymToMatch) throws Exception {
        return getTermsBySynonym("RDO", synonymToMatch);
    }

    public List<String> getRdoTermAccsBySynonym(String ontPrefix, String synonymName) throws Exception {
        String sql = "SELECT term_acc FROM ont_synonyms WHERE synonym_name=? AND term_acc LIKE ?";
        if( !ontPrefix.endsWith("%") ) {
            ontPrefix += "%";
        }
        return StringListQuery.execute(dao, sql, synonymName, ontPrefix);
    }

    /**
     * get terms synonyms of given type within a specified ontology
     * @param ontologyId id of ontology to be searched for; must not be null
     * @param synonymType synonym type
     * @return List of matching TermSynonym objects; could be empty
     * @throws Exception if something wrong happens in spring framework
     */
    public List<TermSynonym> getActiveSynonymsByType(String ontologyId, String synonymType) throws Exception {

        return dao.getActiveSynonymsByType(ontologyId, synonymType);
    }

    public List<TermSynonym> getActiveSynonymsByName(String ontologyId, String synonymName) throws Exception {
        return dao.getActiveSynonymsByName(ontologyId, synonymName);
    }

    /**
     * get accession ids of all active (non-obsolete) terms in given ontology
     * @param ontId ontology id
     * @return set of term accession ids
     * @throws Exception if something wrong happens in spring framework
     */
    public Set<String> getActiveTermAccIds(String ontId) throws Exception {
        String sql = "SELECT term_acc FROM ont_terms WHERE ont_id=? AND is_obsolete=0";
        return new HashSet<>(StringListQuery.execute(dao, sql, ontId));
    }

    public List<TermSynonym> getActiveSynonymsByNamePattern(String ontId, String pattern) throws Exception {
        return dao.getActiveSynonymsByNamePattern(ontId, pattern);
    }
    /**
     * insert new synonym for given term
     * @param synonym OntTermSynonym object to be inserted
     * @param source synonym source
     * @throws Exception if something wrong happens in spring framework
     * @return true if synonym was inserted; false if it was skipped
     */
    public boolean insertTermSynonym(TermSynonym synonym, String source) throws Exception {
        synonym.setCreatedDate(new Date());
        synonym.setLastModifiedDate(synonym.getCreatedDate());
        synonym.setSource(source==null ? "OBO" : source);

        Logger log = LogManager.getLogger("synonymsInserted");
        log.debug(synonym.dump("|"));

        synonym.setKey(dao.insertTermSynonym(synonym));

        // update term synonym cache
        List<TermSynonym> termSynonyms = _termSynonymCache.get(synonym.getTermAcc());
        if( termSynonyms==null ) {
            termSynonyms = new ArrayList<>();
            _termSynonymCache.put(synonym.getTermAcc(), termSynonyms);
        }
        termSynonyms.add(synonym);
        return true;
    }

    /**
     * update last modification date for a list of synonyms
     * @param synonyms collection of TermSynonym objects
     * @return count of rows affected
     * @throws Exception if something wrong happens in spring framework
     */
    public int updateTermSynonymLastModifiedDate(Collection<TermSynonym> synonyms) throws Exception {
        return dao.updateTermSynonymLastModifiedDate(synonyms);
    }

    /**
     * delete a collection of term synonyms
     * @param synonyms collection of term synonyms
     * @return count of rows affected
     * @throws Exception if something wrong happens in spring framework
     */
    public int deleteTermSynonyms(Collection<TermSynonym> synonyms) throws Exception {

        if( synonyms.isEmpty() ) {
            return 0;
        }

        Logger log = LogManager.getLogger("synonymsDeleted");
        for( TermSynonym syn: synonyms ) {
            log.debug(syn.dump("|"));
        }

        return dao.deleteTermSynonyms(synonyms);
    }

    /**
     * get all ontology synonyms for given source modified before given date and time
     *
     * @param ontId id of ontology to be processed
     * @param source source of term synonyms
     * @param dt cut-off date of last modification
     * @return list of TermSynonym objects
     * @throws Exception on spring framework dao failure
     */
    public List<TermSynonym> getTermSynonymsModifiedBefore(String ontId, String source, Date dt) throws Exception{

        return dao.getTermSynonymsModifiedBefore(ontId, source, dt);
    }

    public List<String> getActiveParentTerms(String termAcc) throws Exception {
        String sql = "SELECT t.term_acc FROM ont_dag d,ont_terms t WHERE child_term_acc=? AND parent_term_acc=t.term_acc AND t.is_obsolete=0";
        return StringListQuery.execute(dao, sql, termAcc);
    }

    /**
     * get list of accession ids for terms matching the prefix
     * @param prefix term acc prefix
     * @return list of term accession ids
     * @throws Exception if something wrong happens in spring framework
     */
    public List<String> getAllTermAccIds(String prefix) throws Exception {

        if( prefix.equals("*") )
            prefix = "DOID:";

        String sql = "SELECT t.term_acc FROM ont_terms t WHERE t.term_acc like ?";
        return StringListQuery.execute(dao, sql, prefix+"%");
    }

    public Collection<String> getEfoIdsFromGWAS( boolean efoSinglets ) throws Exception {
        String sql = "SELECT DISTINCT efo_ids FROM GWAS_CATALOG";
        List<String> efoIds = StringListQuery.execute(dao, sql);
        Set<String> uniqueEfoIds = new HashSet<>();
        for( String s: efoIds ) {
            if( s==null ) {
                continue;
            }
            String[] ids = s.split("[,]");

            if( efoSinglets && ids.length!=1 ) {
                continue;
            }

            for( String id: ids ) {
                String id2 = id.trim().replace("_", ":");
                if( id2.startsWith("EFO:") && id2.length()==11 ) {
                    uniqueEfoIds.add(id2);
                }
            }
        }
        return uniqueEfoIds;
    }

    /**
     * distinct OBA ids used as trait ids in the GWAS catalog (column GWAS_CATALOG.efo_ids).
     * OBA:VT... ids are excluded on purpose: they carry a VT id directly (OBA:VT0001253 -> VT:0001253)
     * and so need no name-based mapping.
     * @return set of OBA accession ids (e.g. OBA:2040171), never the OBA:VT... ones
     */
    public Collection<String> getObaIdsFromGWAS() throws Exception {
        String sql = "SELECT DISTINCT efo_ids FROM GWAS_CATALOG";
        List<String> rows = StringListQuery.execute(dao, sql);
        Set<String> obaIds = new HashSet<>();
        for( String s: rows ) {
            if( s==null ) {
                continue;
            }
            for( String id: s.split("[,]") ) {
                String id2 = id.trim().replace("_", ":");
                if( id2.startsWith("OBA:") && !id2.startsWith("OBA:VT") ) {
                    obaIds.add(id2);
                }
            }
        }
        return obaIds;
    }

    public List<Integer> getAnnotatedObjectIds(String accId, boolean withChildren, int speciesTypeKey, int objectKey) throws Exception {
        return annotDAO.getAnnotatedObjectIds(accId, withChildren, speciesTypeKey, objectKey);
    }

    public List<IntStringMapQuery.MapPair> getAnnotatedRgdIds(String accId, int speciesTypeKey) throws Exception {
        return annotDAO.getAnnotatedObjectIdsAndTerms(accId, speciesTypeKey);
    }

    /**
     * return nr of descendant terms for given term
     * @param termAcc term accession id
     * @return count of descendant terms
     * @throws Exception if something wrong happens in spring framework
     */
    public int getDescendantCount(String termAcc) throws Exception {

        return dao.getCountOfDescendants(termAcc);
    }

    /**
     * get active (non-obsolete) descendant (child) terms of given term, recursively
     * @param termAcc term accession id
     * @return list of descendant terms
     * @throws Exception if something wrong happens in spring framework
     */
    public List<Term> getAllActiveTermDescendants(String termAcc) throws Exception {
        return dao.getAllActiveTermDescendants(termAcc);
    }

    public List<String> getAllActiveTermDescendantAccIds(String termAcc) throws Exception {
        String sql = """
            WITH RECURSIVE d AS (
              SELECT child_term_acc FROM ont_dag WHERE parent_term_acc=?
              UNION
              SELECT o.child_term_acc FROM ont_dag o JOIN d ON o.parent_term_acc=d.child_term_acc
            )
            SELECT DISTINCT child_term_acc FROM d
            """;
        return StringListQuery.execute(dao, sql, termAcc);
    }

    /**
     * return nr of ancestor terms for given term
     * @param termAcc term accession id
     * @return count of ancestor terms
     * @throws Exception if something wrong happens in spring framework
     */
    public int getAncestorCount(String termAcc) throws Exception {
        return dao.getCountOfAncestors(termAcc);
    }

    /**
     * check if given term is part of a cycle in ont_dag, i.e. if the term is its own descendant;
     * note: the recursive query terminates on cycles (UNION drops already seen rows), it does not throw an exception
     * as Oracle's CONNECT BY did
     * @param termAcc term accession id
     * @return true if the term is its own descendant
     * @throws Exception if something wrong happens in spring framework
     */
    public boolean isInCycle(String termAcc) throws Exception {
        String sql = """
            WITH RECURSIVE d AS (
              SELECT child_term_acc FROM ont_dag WHERE parent_term_acc=?
              UNION
              SELECT o.child_term_acc FROM ont_dag o JOIN d ON o.parent_term_acc=d.child_term_acc
            )
            SELECT child_term_acc FROM d WHERE child_term_acc=?
            """;
        return !StringListQuery.execute(dao, sql, termAcc, termAcc).isEmpty();
    }

    /**
     * find cycles in ont_dag that go through given term (up to 5 cycles, each at most 10 terms long)
     * @param termAcc term accession id
     * @return list of cycles, each one in format 'TERM1 -[REL]-> TERM2 -[REL]-> TERM1',
     *   rotated so it starts at its alphabetically lowest term (the same cycle is reported the same way from every term)
     * @throws Exception if something wrong happens in spring framework
     */
    public List<String> getCycles(String termAcc) throws Exception {
        String sql = """
            WITH RECURSIVE p AS (
              SELECT d.child_term_acc AS acc, ARRAY[d.parent_term_acc::TEXT, d.child_term_acc::TEXT] AS terms,
                ARRAY[d.ont_rel_id::TEXT] AS rels
              FROM ont_dag d WHERE d.parent_term_acc=?
              UNION ALL
              SELECT d.child_term_acc, p.terms||d.child_term_acc::TEXT, p.rels||d.ont_rel_id::TEXT
              FROM p JOIN ont_dag d ON d.parent_term_acc=p.acc
              WHERE NOT d.child_term_acc = ANY(p.terms[2:]) AND CARDINALITY(p.terms)<10
            )
            SELECT ARRAY_TO_STRING(terms,' ')||'|'||ARRAY_TO_STRING(rels,' ') FROM p WHERE acc=? LIMIT 5
            """;
        List<String> cycles = new ArrayList<>();
        for( String row: StringListQuery.execute(dao, sql, termAcc, termAcc) ) {
            String[] parts = row.split("\\|");
            String[] terms = parts[0].split(" "); // first and last term are the same
            String[] rels = parts[1].split(" ");
            int n = rels.length;

            // rotate the cycle to start at the lowest term
            int start = 0;
            for( int i=1; i<n; i++ ) {
                if( terms[i].compareTo(terms[start]) < 0 ) {
                    start = i;
                }
            }
            StringBuilder buf = new StringBuilder(terms[start]);
            for( int i=0; i<n; i++ ) {
                int j = (start+i) % n;
                buf.append(" -[").append(rels[j]).append("]-> ").append(terms[(j+1) % n]);
            }
            cycles.add(buf.toString());
        }
        return cycles;
    }

    public int getAnnotatedObjectCount(String accId, int objectKey, int speciesTypeKey, boolean withChildren) throws Exception {
        return annotDAO.getAnnotatedObjectCount(accId, withChildren, speciesTypeKey, objectKey);
    }

    private static Map<String,Set<Integer>> filterIdList = new ConcurrentHashMap<>();

    public int getAnnotatedObjectCount(String accId, int objectKey, int speciesTypeKey, boolean withChildren, String filter) throws Exception {

        if (filter == null || filter.equals("")) {
            return getAnnotatedObjectCount(accId, objectKey, speciesTypeKey, withChildren);
        }

        List<Integer> ids = annotDAO.getAnnotatedObjectIds(accId, withChildren, speciesTypeKey, objectKey);


        String key = objectKey + "-" + speciesTypeKey + "-" + withChildren + "-" + filter;

        Set<Integer> filterIds = filterIdList.get(key);
        if( filterIds==null ) {
            filterIds = new HashSet<>(annotDAO.getAnnotatedObjectIds(filter, withChildren, speciesTypeKey, objectKey));
            filterIdList.put(key, filterIds);
        }

        int cnt = 0;
        for (Integer id: ids) {
            if (filterIds.contains(id)) {
                cnt++;
            }
        }

        return cnt;
    }

    /**
     * Get annotated-object counts for a term in a SINGLE grouped query, broken down by
     * species type and object type.
     *
     * <p>This replaces up to (#speciesTypeKeys x #objectKeys) individual
     * {@link #getAnnotatedObjectCount} calls -- each of which re-scanned the same term_acc
     * slice of the 500M+ row full_annot_index -- with one scan aggregated by
     * GROUP BY species_type_key, object_key. For high-level terms this is ~40-60x faster.
     *
     * @param accId term accession id
     * @param withChildren true to count annotations to the term and all its descendants
     *                     (uses full_annot_index); false for direct annotations only (full_annot)
     * @param speciesTypeKeys species type keys to include
     * @param objectKeys object keys to include
     * @return list of int[]{speciesTypeKey, objectKey, count}; only non-zero counts are returned
     */
    public List<int[]> getAnnotatedObjectCounts(String accId, boolean withChildren,
            Collection<Integer> speciesTypeKeys, int[] objectKeys) throws Exception {

        // species/object keys are trusted integer constants -> inline them as IN-lists
        StringBuilder spIn = new StringBuilder();
        for( Integer sp: speciesTypeKeys ) {
            if( spIn.length()>0 ) spIn.append(',');
            spIn.append(sp.intValue());
        }
        StringBuilder okIn = new StringBuilder();
        for( int ok: objectKeys ) {
            if( okIn.length()>0 ) okIn.append(',');
            okIn.append(ok);
        }

        String sql;
        if( withChildren ) {
            sql = "SELECT r.species_type_key, r.object_key, COUNT(DISTINCT r.rgd_id) \n" +
                  "FROM full_annot_index i, full_annot a, rgd_ids r \n" +
                  "WHERE i.term_acc=? AND i.full_annot_key=a.full_annot_key AND a.annotated_object_rgd_id=r.rgd_id \n" +
                  "  AND r.object_status='ACTIVE' \n" +
                  "  AND r.species_type_key IN ("+spIn+") AND r.object_key IN ("+okIn+") \n" +
                  "GROUP BY r.species_type_key, r.object_key";
        } else {
            sql = "SELECT r.species_type_key, r.object_key, COUNT(DISTINCT r.rgd_id) \n" +
                  "FROM full_annot a, rgd_ids r \n" +
                  "WHERE a.term_acc=? AND a.annotated_object_rgd_id=r.rgd_id \n" +
                  "  AND r.object_status='ACTIVE' \n" +
                  "  AND r.species_type_key IN ("+spIn+") AND r.object_key IN ("+okIn+") \n" +
                  "GROUP BY r.species_type_key, r.object_key";
        }

        AnnotCountQuery q = new AnnotCountQuery(annotDAO.getDataSource(), sql);
        List<int[]> results = new ArrayList<>();
        for( Object o: annotDAO.execute(q, accId) ) {
            results.add((int[]) o);
        }
        return results;
    }

    /** row mapper for {@link #getAnnotatedObjectCounts}: species_type_key, object_key, count */
    private static class AnnotCountQuery extends MappingSqlQuery {
        AnnotCountQuery(DataSource ds, String sql) {
            super(ds, sql);
        }
        protected Object mapRow(ResultSet rs, int rowNum) throws SQLException {
            return new int[]{ rs.getInt(1), rs.getInt(2), rs.getInt(3) };
        }
    }

    public TermStats getTermWithStats(String termAcc) throws Exception {
        return getTermWithStats(termAcc, null);
    }

    public TermStats getTermWithStats(String termAcc, String filter) throws Exception {

        TermStats ts = new TermStats();
        ts.setTermAccId(termAcc);
        ts.term = dao.getTermWithStats(termAcc, null,filter);
        return ts;
    }

    /**
     * update term stats
     * @param stats term stats: term accession id + annotation counts
     * @throws Exception if something wrong happens in spring framework
     */
    public void updateTermStats(TermStats stats) throws Exception {

        // stat update
        if( !stats.statsAreDirty ) {
            return;
        }

        if( stats.getFilter()==null ) {
            updateTermStatsWithoutFilter(stats);
        } else {
            updateTermStatsWithFilter(stats);
        }
    }

    void updateTermStatsWithoutFilter(TermStats stats) throws Exception {
        // stats to be added
        if( !stats.statsToBeAdded.isEmpty() ) {
            BatchSqlUpdate bsu = new BatchSqlUpdate(annotDAO.getDataSource(),
            """
                INSERT INTO ont_term_stats2
                (term_acc,last_modified_date,species_type_key,object_key,with_children,stat_name,stat_value,filter)
                VALUES(?,LOCALTIMESTAMP(0),?,?,?,?,?,NULL)
                """,
                new int[]{Types.VARCHAR, Types.INTEGER, Types.INTEGER, Types.INTEGER, Types.VARCHAR, Types.INTEGER});
            bsu.compile();
            for( TermStat ts: stats.statsToBeAdded ) {
                bsu.update(ts.getTermAcc(), ts.getSpeciesTypeKey(), ts.getObjectKey(), ts.getWithChildren(),
                        ts.getStatName(), ts.getStatValue());
            }

            annotDAO.executeBatch(bsu);
        }

        // stats to be deleted
        if( !stats.statsToBeDeleted.isEmpty() ) {
            BatchSqlUpdate bsu = new BatchSqlUpdate(annotDAO.getDataSource(),
                "DELETE FROM ont_term_stats2 "+
                "WHERE term_acc=? AND species_type_key=? AND object_key=? AND with_children=? AND stat_name=? AND filter IS NULL",
                new int[]{Types.VARCHAR, Types.INTEGER, Types.INTEGER, Types.INTEGER, Types.VARCHAR});
            bsu.compile();
            for( TermStat ts: stats.statsToBeDeleted ) {
                bsu.update(ts.getTermAcc(), ts.getSpeciesTypeKey(), ts.getObjectKey(), ts.getWithChildren(),
                        ts.getStatName());
            }
            annotDAO.executeBatch(bsu);
        }

        // stats to be updated
        if( !stats.statsToBeUpdated.isEmpty() ) {
            BatchSqlUpdate bsu = new BatchSqlUpdate(annotDAO.getDataSource(),
                "UPDATE ont_term_stats2 "+
                "SET stat_value=?,last_modified_date=LOCALTIMESTAMP(0) "+
                "WHERE term_acc=? AND species_type_key=? AND object_key=? AND with_children=? AND stat_name=? AND filter IS NULL",
                new int[]{Types.INTEGER, Types.VARCHAR, Types.INTEGER, Types.INTEGER, Types.INTEGER, Types.VARCHAR});
            bsu.compile();
            for( TermStat ts: stats.statsToBeUpdated ) {
                bsu.update(ts.getStatValue(), ts.getTermAcc(), ts.getSpeciesTypeKey(), ts.getObjectKey(),
                        ts.getWithChildren(), ts.getStatName());
            }
            annotDAO.executeBatch(bsu);
        }
    }

    void updateTermStatsWithFilter(TermStats stats) throws Exception {
        // stats to be added
        if( !stats.statsToBeAdded.isEmpty() ) {
            BatchSqlUpdate bsu = new BatchSqlUpdate(annotDAO.getDataSource(),
                "INSERT INTO ont_term_stats2 "+
                "(term_acc,last_modified_date,species_type_key,object_key,with_children,stat_name,stat_value,filter) "+
                "VALUES(?,LOCALTIMESTAMP(0),?,?,?,?,?,?)",
                new int[]{Types.VARCHAR, Types.INTEGER, Types.INTEGER, Types.INTEGER, Types.VARCHAR, Types.INTEGER, Types.VARCHAR});
            bsu.compile();
            for( TermStat ts: stats.statsToBeAdded ) {
                bsu.update(ts.getTermAcc(), ts.getSpeciesTypeKey(), ts.getObjectKey(), ts.getWithChildren(),
                        ts.getStatName(), ts.getStatValue(), ts.getFilter());
            }

            annotDAO.executeBatch(bsu);
        }

        // stats to be deleted
        if( !stats.statsToBeDeleted.isEmpty() ) {
            BatchSqlUpdate bsu = new BatchSqlUpdate(annotDAO.getDataSource(),
                "DELETE FROM ont_term_stats2 "+
                "WHERE term_acc=? AND species_type_key=? AND object_key=? AND with_children=? AND stat_name=? AND filter=?",
                new int[]{Types.VARCHAR, Types.INTEGER, Types.INTEGER, Types.INTEGER, Types.VARCHAR, Types.VARCHAR});
            bsu.compile();
            for( TermStat ts: stats.statsToBeDeleted ) {
                bsu.update(ts.getTermAcc(), ts.getSpeciesTypeKey(), ts.getObjectKey(), ts.getWithChildren(),
                        ts.getStatName(), ts.getFilter());
            }
            annotDAO.executeBatch(bsu);
        }

        // stats to be updated
        if( !stats.statsToBeUpdated.isEmpty() ) {
            BatchSqlUpdate bsu = new BatchSqlUpdate(annotDAO.getDataSource(),
                "UPDATE ont_term_stats2 "+
                "SET stat_value=?,last_modified_date=LOCALTIMESTAMP(0) "+
                "WHERE term_acc=? AND species_type_key=? AND object_key=? AND with_children=? AND stat_name=? AND filter=?",
                new int[]{Types.INTEGER, Types.VARCHAR, Types.INTEGER, Types.INTEGER, Types.INTEGER, Types.VARCHAR, Types.VARCHAR});
            bsu.compile();
            for( TermStat ts: stats.statsToBeUpdated ) {
                bsu.update(ts.getStatValue(), ts.getTermAcc(), ts.getSpeciesTypeKey(), ts.getObjectKey(),
                        ts.getWithChildren(), ts.getStatName(), ts.getFilter());
            }
            annotDAO.executeBatch(bsu);
        }
    }

    /**
     * examines all terms and all active terms that do not appear in ontology dag trees
     * receive 'obsolete' status = 2
     * @param ontId ontology id
     * @return count of terms made obsolete
     * @throws Exception if something wrong happens in spring framework
     */
    int obsoleteOrphanedTerms(String ontId) throws Exception {

        // fix for GO
        if( ontId.equals("GO") ) {
            return obsoleteOrphanedTerms("BP") + obsoleteOrphanedTerms("MF") + obsoleteOrphanedTerms("CC");
        }

        // check if there are orphaned terms
        List<Term> orphanedTerms = dao.getOrphanedTerms(ontId);
        if( orphanedTerms.isEmpty() )
            return 0; // no  orphaned terms

        // never obsolete terms for RDO ontology! only report the issue
        if( getOntologiesWithSuppressedTermObsoletion().contains(ontId) ) {
            System.out.println("OBSOLETE "+ontId+" TERMS: ");
            for( Term term: orphanedTerms ) {
                System.out.println("  "+term.dump("|"));
            }
            return 0;
        }

        // dump terms to be obsoleted into 'obsoletedTerms.log'
        Logger log = LogManager.getLogger("obsoletedTerms");
        for( Term term: orphanedTerms ) {
            log.debug(term.dump("|"));
        }

        // finally obsolete the orphaned terms
        return dao.obsoleteOrphanedTerms(ontId);
    }

    /**
     * this method examined all term accession ids, and if the terms are not in database, they are inserted
     * @param terms list of terms
     * @param counters CounterPool object
     * @throws Exception if something wrong happens in spring framework
     */
    public synchronized void ensureTermsAreInDatabase(List<Term> terms, CounterPool counters) throws Exception {

        for( Term term: terms ) {
            if( term.getAccId()==null ) {
                continue;
            }
            Term termInDb = getTerm(term.getAccId());
            if( termInDb==null ) {
                insertTerm(term, counters);
            }
        }
    }

    public List<TermXRef> getTermXRefs(String termAcc) throws Exception {
        return dao.getTermXRefs(termAcc);
    }

    public int insertTermXRefs(List<TermXRef> xrefs) throws Exception {
        for( TermXRef xref: xrefs ) {
            logInsertedXRefs.debug(xref.dump("|"));
            dao.insertTermXRef(xref);
        }
        return xrefs.size();
    }

    public int deleteTermXRefs(List<TermXRef> xrefs) throws Exception {
        for( TermXRef xref: xrefs ) {
            logDeletedXRefs.debug(xref.dump("|"));
            dao.deleteTermXRef(xref);
        }
        return xrefs.size();
    }

    public int updateTermXRefDescriptions(List<TermXRef> xrefs) throws Exception {
        for( TermXRef xref: xrefs ) {
            logDescChangedXRefs.debug(xref.dump("|"));
            dao.updateTermXRefDescription(xref);
        }
        return xrefs.size();
    }

    /**
     * check if a given term is a descendant, either direct or indirect descendant of a given term;
     * f.e. 'inbred strain' / 'SS' / 'SS/Jr' <br>
     *      term 'SS/Jr' is a (direct) descendant of ancestor term 'SS' <br>
     *      term 'SS/Jr' is a (indirect) descendant of ancestor term 'inbred strain' <br>
     * @param termAcc accession id of the term in question
     * @param ancestorTermAcc accession id of the ancestor term
     * @return true if the term is a descendant of the ancestor term
     * @throws Exception if something wrong happens in spring framework
     */
    public boolean isDescendantOf(String termAcc, String ancestorTermAcc) throws Exception {
        if( termAcc.equals(ancestorTermAcc) ) {
            return false;
        }
        return dao.isDescendantOf(termAcc, ancestorTermAcc);
    }

    /**
     * get diagram count for a given pathway term
     * @param pathwayAccId pathway term accession id
     * @param withChildren if true also examine the pathway child terms
     * @return count of diagrams for given pathway term
     * @throws Exception if something wrong happens in spring framework
     */
    public int getDiagramCount(String pathwayAccId, boolean withChildren) throws Exception {

        int diagramCount = 0;
        if( withChildren ) {
            diagramCount = pathwayDAO.getCountOfCuratedPathwaysForTermDescendants(pathwayAccId);
            // note: this is the diagram count only for the child terms
        }

        if( pathwayDAO.getPathway(pathwayAccId) !=null ) {
            diagramCount++;
        }
        return diagramCount;
    }


    public List<StringMapQuery.MapPair> getDagForOntologyPrefix(String ontPrefix) throws Exception {
        String sql = "SELECT parent_term_acc,child_term_acc FROM ont_dag WHERE parent_term_acc like '"+ontPrefix+"%'";
        return StringMapQuery.execute(dao, sql);
    }

    public int getObjectKey(int rgdId) throws Exception {
        Integer objectKey = _objectKeyCache.get(rgdId);
        if( objectKey!=null ) {
            return objectKey;
        }
        RgdId id = rgdDAO.getRgdId2(rgdId);
        if( id==null ) {
            objectKey = 0;
        } else {
            objectKey = id.getObjectKey();
        }
        _objectKeyCache.put(rgdId, objectKey);
        return objectKey;
    }

    Map<Integer,Integer> _objectKeyCache = new ConcurrentHashMap<>();

    public String getObjectSymbol(int rgdId) throws Exception {
        String objectSymbol = _objectSymbolCache.get(rgdId);
        if( objectSymbol!=null ) {
            return objectSymbol;
        }
        Object o = rgdDAO.getObject(rgdId);
        if( o==null || !(o instanceof ObjectWithSymbol) ) {
            objectSymbol = "";
        } else {
            objectSymbol = ((ObjectWithSymbol)o).getSymbol();
        }
        _objectSymbolCache.put(rgdId, objectSymbol);
        return objectSymbol;
    }

    Map<Integer,String> _objectSymbolCache = new ConcurrentHashMap<>();


    public void checkForCycles(String ontId) throws Exception {

        if( ontId.equals("*") ) {
            logStatus.info("checking for cycles all public ontologies");

            // run checks for every public ontology
            for( Ontology o: this.dao.getOntologies() ) {
                if( o.isPublic() ) {
                    checkForCycles(o.getId());
                }
            }
            logStatus.info("checking for cycles all public ontologies: done!");
            logStatus.info("---");
            return;
        }

        logStatus.info("START check for cycles for ontology "+ontId);

        List<String> accIds;
        String sql = "SELECT term_acc FROM ont_terms WHERE is_obsolete=0 AND ont_id=?";
        accIds = StringListQuery.execute(dao, sql, ontId);
        Collections.shuffle(accIds);
        logStatus.debug("active terms loaded: "+accIds.size()+" progress interval 15sec");

        long time0 = System.currentTimeMillis();
        final AtomicLong[] stats = {new AtomicLong(time0), new AtomicLong(0)};
        final Set<String> cyclesReported = ConcurrentHashMap.newKeySet();
        accIds.parallelStream().forEach(accId -> {
            // test if the newly inserted DAG does not form loops
            try {
                if( isInCycle(accId) ) {
                    logStatus.warn("   WARNING: CYCLE found for "+accId);
                    // report every cycle only once, even if it is found from several of its terms
                    for( String cycle: getCycles(accId) ) {
                        if( cyclesReported.add(cycle) ) {
                            logStatus.warn("      CYCLE: "+cycle);
                        }
                    }
                }
            } catch(Exception e) {
                logStatus.warn("   ERROR: cycle check failed for "+accId+": "+e.getMessage());
            }

            // every 15sec print out progress
            long accIdsProcessed = stats[1].incrementAndGet();
            long time2 = System.currentTimeMillis();
            long time1 = stats[0].get();
            if( time2- time1 > 15000 ) {
                stats[0].set(time2);
                long percent = (100 * accIdsProcessed) / accIds.size();
                logStatus.debug(accIdsProcessed + " ("+ percent+"%),  threads=" + Thread.activeCount());
            }
        });
        long accIdsProcessed = stats[1].get();
        logStatus.debug(accIdsProcessed + ". threads=" + Thread.activeCount());
        logStatus.info("   DONE  time elapsed: "+Utils.formatElapsedTime(time0, System.currentTimeMillis()));
    }

    public boolean isMimIdInactive(String mimId) throws Exception {
        Omim omim = getOmimByNr(mimId);
        return omim!=null && !omim.getStatus().equals("live");
    }

    // mimNr paramaeter could be '123456', 'MIM:123456' or 'OMIM:123456'
    public Omim getOmimByNr(String mimNr) throws Exception {

        // mim nr must be exactly 6 digits
        if( mimNr==null || mimNr.length()<6 ) {
            return null;
        }
        if( mimNr.length()>6 ) {
            mimNr = mimNr.substring( mimNr.length()-6 );
        }
        return omimDAO.getOmimByNr(mimNr);
    }

    public Set<String> getOmimIdsInRdo() throws Exception {
        List<TermSynonym> syns = dao.getActiveSynonymsByNamePattern("RDO", "MIM:%");
        Set<String> mimIds = new HashSet<>();
        for( TermSynonym tsyn: syns ) {
            mimIds.add(tsyn.getName());
        }
        return mimIds;
    }

    public List<String> getOmimPSTermAccForChildTerm(String childTermAcc, CounterPool counters) throws Exception {
        String sql = """
                SELECT term_acc FROM ont_synonyms WHERE synonym_name IN
                (SELECT phenotypic_series_number omim_ps FROM omim_phenotypic_series WHERE phenotype_mim_number IN
                 (SELECT synonym_name FROM ont_synonyms WHERE term_acc=? AND synonym_name like 'MIM:______')
                )
                """;
        List<String> termAccIds = StringListQuery.execute(dao, sql, childTermAcc);
        return termAccIds;
    }

    public List<String> getChildParentDoMappings() throws Exception {
        String sql = "SELECT CONCAT(child_term_acc,'|',parent_term_acc) FROM omim_ps_custom_do";
        return StringListQuery.execute(dao, sql);
    }

    public void insertChildParentDoMapping(String childTermAcc, String parentTermAcc) throws Exception {
        String sql = "INSERT INTO omim_ps_custom_do (child_term_acc,parent_term_acc) VALUES(?,?)";
        dao.update(sql, childTermAcc, parentTermAcc);
    }

    public void deleteChildParentDoMapping(String childTermAcc, String parentTermAcc) throws Exception {
        String sql = "DELETE FROM omim_ps_custom_do WHERE child_term_acc=? AND parent_term_acc=?";
        dao.update(sql, childTermAcc, parentTermAcc);
    }

    public void setOntologiesWithSuppressedTermObsoletion(Set<String> ontologiesWithSuppressedTermObsoletion) {
        this.ontologiesWithSuppressedTermObsoletion = ontologiesWithSuppressedTermObsoletion;
    }

    public Set<String> getOntologiesWithSuppressedTermObsoletion() {
        return ontologiesWithSuppressedTermObsoletion;
    }
}
