import hashlib
import os
from pathlib import Path
from unittest.mock import patch

import test_support
from exploration_fixtures import ExplorationStoreTestCase, source, data
from declarative_features import analyze_model
from declarative_selection import DeclarativeSelector, interview, catalog, log_activities


def candidate(sid, labels):
    return {'solution_id':sid,'digest':str(sid),'facts':analyze_model(source(sid,labels))}


class DeclarativeTests(ExplorationStoreTestCase):
    def test_native_markings_tau_and_duplicate_labels(self):
        row=source(1,('A','B'))
        row['transitions'].append({'id':'silent','invisible':True,'label':'A'})
        row['arcs'] += [{'id':'s1','source':'p1','target':'silent'}, {'id':'s2','source':'silent','target':'p1'}]
        facts=analyze_model(row)
        self.assertFalse(facts['repeat_any'])  # A tau loop is not visible rework.
        self.assertEqual(2,facts['activity_count'])
        self.assertEqual({'A':True,'B':True},facts['required'])
        self.assertTrue(analyze_model(source(2,('A','A')))['repeat']['A'])

    def test_visible_loop_optional_task_and_weighted_firing(self):
        row=source(1,('A','B'))
        row['transitions'].append({'id':'loop','invisible':False,'label':'Rework'})
        row['arcs'] += [{'id':'l1','source':'p1','target':'loop'}, {'id':'l2','source':'loop','target':'p1'}]
        facts=analyze_model(row)
        self.assertTrue(facts['repeat']['Rework'])
        self.assertFalse(facts['required']['Rework'])
        self.assertFalse(facts['repeat']['A'])
        self.assertTrue(analyze_model(source(2,('A','B'),weight=2))['behavior_complete'])
        broken=source(3,('A','B'),weight=2)
        broken['initial_marking'][0]['tokens']=1
        self.assertIsNone(analyze_model(broken)['repeat_any'])

    def test_unreachable_cycle_does_not_prove_repetition_and_bounds_are_unknown(self):
        row=source(1,('A','B'))
        row['places'].append({'id':'dead'})
        row['transitions'].append({'id':'unreachable','invisible':False,'label':'A'})
        row['arcs'] += [{'id':'d1','source':'dead','target':'unreachable'}, {'id':'d2','source':'unreachable','target':'dead'}]
        facts=analyze_model(row)
        self.assertFalse(facts['repeat_any'])
        limited=analyze_model(source(2,('A','B')),max_states=1)
        self.assertFalse(limited['behavior_complete'])
        self.assertIsNone(limited['repeat_any'])
        self.assertIsNone(limited['required']['A'])

    def test_native_final_stops_trace_and_multiple_final_markings(self):
        row=source(1,('A','B'))
        row['final_markings']=[[{'place_id':'p1','tokens':1}],[{'place_id':'p2','tokens':1}]]
        facts=analyze_model(row)
        self.assertFalse(facts['required']['B'])
        self.assertFalse(facts['repeat_any'])

    def test_parallel_join_fires_only_with_both_tokens(self):
        row={'places':[{'id':f'p{i}'} for i in range(6)],
             'transitions':[{'id':'split','label':'tau','invisible':True},{'id':'join','label':'tau','invisible':True},
                            {'id':'a','label':'A','invisible':False},{'id':'b','label':'B','invisible':False}],
             'initial_marking':[{'place_id':'p0','tokens':1}],
             'final_markings':[[{'place_id':'p5','tokens':1}]],
             'arcs':[{'source':u,'target':v} for u,v in [('p0','split'),('split','p1'),('split','p2'),
                     ('p1','a'),('a','p3'),('p2','b'),('b','p4'),('p3','join'),('p4','join'),('join','p5')]]}
        facts=analyze_model(row)
        self.assertTrue(facts['behavior_complete'])
        self.assertEqual({'A':True,'B':True},facts['required'])
        self.assertFalse(facts['repeat_any'])

    def test_positive_completion_witness_survives_an_unrelated_state_limit(self):
        row=source(1,('End',))
        row['places'].append({'id':'extra'})
        row['transitions'] += [{'id':'t1loop','label':'A','invisible':False},{'id':'t2grow','label':'G','invisible':False}]
        row['arcs'] += [{'source':u,'target':v} for u,v in [('p0','t1loop'),('t1loop','p0'),
                       ('p0','t2grow'),('t2grow','p0'),('t2grow','extra')]]
        facts=analyze_model(row,max_states=2)
        self.assertFalse(facts['behavior_complete'])
        self.assertTrue(facts['repeat']['A'])
        self.assertIsNone(facts['repeat']['End'])

    def test_fallback_identity_keeps_metadata_labels_distinct(self):
        rows=[source(1,('A',)),source(2,('B',))]
        # Fixtures deliberately omit labels from their PNML; the native
        # metadata remains authoritative and must be part of cache identity.
        self.assertEqual(rows[0]['original_pnml'],rows[1]['original_pnml'])
        self.store.save_completed_experiment(data(),rows)
        with patch('declarative_selection.log_activities',side_effect=PermissionError('log is not readable')):
            result=DeclarativeSelector(self.store).evaluate('original-exp',{})
        self.assertEqual(2,result['structure_count'])
        self.assertIsNone(result['log_activity_count'])

    def test_dynamic_questions_skip_and_structure_weighting(self):
        a,b=candidate(1,('A',)),candidate(2,('A','B'))
        result=interview([a,b],{})
        self.assertEqual('activity_count',result['next_question']['id'])
        # Extra copies do not change the question distribution.
        duplicate={**a,'solution_id':3}
        copied=interview([a,b,duplicate],{})
        self.assertEqual(result['next_question'],copied['next_question'])
        narrowed=interview([a,b],{'answers':{'activity_count':{'min':2,'max':2}}})
        self.assertEqual(2,narrowed['selected_solution_id'])
        self.assertIsNone(narrowed['next_question'])
        self.assertEqual(1,narrowed['exact_count'])
        skipped=interview([a,b],{'skipped':['activity_count']})
        self.assertNotEqual('activity_count',skipped['next_question']['id'])

    def test_impossible_request_returns_nearest_without_saturating_count_distance(self):
        candidates=[candidate(1,('A',)),candidate(2,('A','B','C'))]
        result=interview(candidates,{'answers':{'activity_count':{'min':100,'max':100}}})
        self.assertEqual(0,result['exact_count'])
        self.assertEqual(2,result['selected_solution_id'])
        self.assertEqual('conflict',result['suggestions'][0]['checks'][0]['status'])
        self.assertFalse(result['synthesis_available'])

    def test_unverified_facts_never_count_as_exact_or_no(self):
        c=candidate(1,('A',));c['facts']['repeat_any']=None
        result=interview([c],{'answers':{'repeat_any':False}})
        self.assertEqual(0,result['exact_count'])
        self.assertEqual('unverified',result['suggestions'][0]['checks'][0]['status'])

    def test_conflicting_preferences_keep_all_models_and_explain_the_nearest(self):
        a,b=candidate(1,('A',)),candidate(2,('B',))
        include=next(r for r in catalog([a,b]) if r.get('fact')=='include' and r['label']=='A')
        result=interview([a,b],{'answers':{'activity_count':{'min':0,'max':0},include['id']:True}})
        self.assertEqual(0,result['exact_count'])
        self.assertEqual(2,len(result['suggestions']))
        self.assertEqual(1,result['selected_solution_id'])
        self.assertEqual(['conflict','satisfied'],[c['status'] for c in result['suggestions'][0]['checks']])

    def test_ties_are_explicit_and_input_order_does_not_choose_a_winner(self):
        a,b=candidate(1,('A',)),candidate(2,('B',))
        first=interview([a,b],{'answers':{'activity_count':{'min':1,'max':1}}})
        reversed_result=interview([b,a],{'answers':{'activity_count':{'min':1,'max':1}}})
        self.assertEqual(2,first['nearest_count'])
        self.assertEqual(2,first['exact_count'])
        self.assertEqual(first['selected_solution_id'],reversed_result['selected_solution_id'])

    def test_manual_log_activity_absent_from_all_models_and_validation(self):
        a=candidate(1,('A',))
        rule=next(r for r in catalog([a],['A','Missing']) if r.get('label')=='Missing' and r.get('fact')=='include')
        result=interview([a],{'answers':{rule['id']:True}},log_labels=['A','Missing'])
        self.assertEqual(0,result['exact_count'])
        self.assertEqual(2,result['log_activity_count'])
        for payload in [{'answers':[]},{'answers':{'repeat_any':'false'}},{'answers':{'missing':True}},
                        {'answers':{'activity_count':{'min':True,'max':4}}},{'answers':{'activity_count':{'min':3,'max':2}}}, {'skipped':[{}]}]:
            with self.subTest(payload=payload),self.assertRaises(ValueError):interview([a],payload)

    def test_api_real_persistence_original_validation_and_front_only(self):
        import api
        from api.manager import OptimizationJobManager
        manager=OptimizationJobManager('http://unused','sqlite:///'+self.directory.name+'/api.db',10)
        self.addCleanup(manager.job_store.engine.dispose)
        previous=api.get_manager();api.set_manager(manager);self.addCleanup(api.set_manager,previous)
        rows=[source(1,('A',)),source(2,('A','B')),source(3,('A','B','C'))]
        rows[2]['is_pareto']=False
        manager.job_store.save_completed_experiment(data(),rows)
        client=api.app.test_client();path='/experiments/original-exp/declarative-selection'
        result=client.post(path,json={})
        self.assertEqual(200,result.status_code,result.json)
        self.assertEqual(2,result.json['candidate_count'])
        with patch('declarative_selection.analyze_model',side_effect=AssertionError('cache was not used')):
            narrowed=client.post(path,json={'answers':{'activity_count':{'min':2,'max':2}},'front_version':result.json['front_version']})
        self.assertEqual(200,narrowed.status_code,narrowed.json)
        expected=manager.job_store.get_experiment_solutions('original-exp','pareto')[1]['solution_id']
        self.assertEqual(expected,narrowed.json['selected_solution_id'])
        self.assertEqual(409,client.post(path,json={'front_version':'stale'}).status_code)
        self.assertEqual(400,client.post(path,json=[]).status_code)
        self.assertEqual(404,client.post('/experiments/missing/declarative-selection',json={}).status_code)
        self.assertIn(path.replace('original-exp','{experiment_id}'),client.get('/openapi.json').json['paths'])

    def test_log_count_requires_matching_original_hash(self):
        root=Path(self.directory.name);path=root/'log.xes'
        path.write_text('<log><trace><string key="concept:name" value="case"/><event><string key="concept:name" value="A"/></event><event><string key="concept:name" value="B"/></event></trace></log>')
        experiment={'log_path':str(path),'log_sha256':hashlib.sha256(path.read_bytes()).hexdigest()}
        with patch.dict(os.environ,{'LOGS_ROOT':str(root)}):
            self.assertEqual(['A','B'],log_activities(experiment))
            self.assertIsNone(log_activities({**experiment,'log_sha256':'wrong'}))
            self.assertIsNone(log_activities({**experiment,'log_path':'/etc/passwd'}))
